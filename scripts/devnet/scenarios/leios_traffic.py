# SPDX-License-Identifier: Apache-2.0
"""The `leios-traffic` scenario (#73, #54): REFERENCE ONLY, a Leios-build cluster that endorses, votes and certifies.

`up-dijkstra`'s cluster never announces an endorser block (EB): its pools have no BLS key, and its load never fills
the ranking block (RB). This scenario starts the same cluster (`dijkstra.make_network`, `dijkstra.start_nodes`) and
adds what the reference needs for each step of Linear Leios, then judges the reference nodes' chains. Without
`--follow`, Scarab runs no node here, and the run is the private judge its Leios follower and forger are checked
against; with `--follow`, the Scala node follows the cluster from its start and is judged against it as well
(`leios_follow.py`).

- **BLS keys.** Each pool makes a BLS key pair (`cardano-cli dijkstra node key-gen-BLS`) and its node is started with
  the signing key (`--shelley-bls-key`, cardano-node b004fe0c `Cardano/Node/Protocol/Shelley.hs:190-192`). Once the
  chain is in Dijkstra, one transaction re-registers every pool with a Dijkstra registration certificate built from
  that key (`stake-pool registration-certificate --bls-signing-key-file`, as cardano-node's
  `LeiosStakePoolRegistration` test does, lines 106-152). On final W49 the next boundary runs SNAP before POOLUPDATE. The following mark takes
  the new keys and then rotates into the committee's set position. The load starts at that third boundary
  (`committee_delay`), or at the second boundary on the earlier ledger pins that updated the pools before SNAP.
- **Overflow.** A forger puts the oldest mempool transactions that fit the RB in the RB and announces an EB for the
  ones after them that fit the EB (ouroboros-consensus 2416493b `NodeKernel/Forge.hs:784-801`,
  `Mempool/API.hs:455-466`), and announces none when that second part is empty (`Shelley/Ledger/Forge.hs:171-177`).
  The RB holds `maxBlockBodySize - 1024` bytes of transactions (`Shelley/Ledger/Mempool.hs:207-208, 433-443`), with
  the block's execution units and reference script bytes as further limits (lines 641-650, 759-771); simple
  transactions meet only the byte limit. The load is transactions padded with metadata to about 14 KB, built
  offline from chained fan-outs. Whenever the mempool holds less than `--overflow` (1.5) RBs, a wave tops it up to
  that (`wave_size`), until a node's log shows a certifying block forged.
- **Diffusion.** Before rc-2026w49 a node offered an EB onward only when its slot was `LeiosMinOfferLead` or more
  past the node's immutable tip (`LeiosDemoLogic.hs:2353-2363` at ouroboros-consensus 2416493b); the testnet's
  1,200 slots exceed this cluster's immutable lag of about k/f slots, so the cluster sets a small lead. The
  rc-2026w49 node reads no such key and offers what it acquires while the announcement is relayed
  (`leiosOfferRelay`, ouroboros-consensus a65b396b `Ouroboros/Consensus/Leios/NotifyLog.hs:184-217`), as the Scala
  node does; the key is written for older images only.
- **Timing.** A vote opens three announcement periods after the announcing slot and closes a vote period later, in
  wall-clock time (`LeiosDemoTypes.hs:2819-2826`; `LeiosVoting.hs:174-212`), and the voter's selection must still
  end in the announcing RB (`LeiosVoting.hs:338-341`). Only the RB's child can certify, and only when it is at least
  `3 announcement + vote + diffusion` later (`NodeKernel/Forge.hs:345-370`, `LeiosDemoTypes.hs:2834-2852`). The
  cluster keeps the testnet's proportions: its Leios periods are the testnet's scaled by the slot length
  (`dijkstra_spec`), so the certification gap is the testnet's 14 slots, and its f is the testnet's 0.05, so an
  announcing RB's child comes late enough about half the time (`certifiable_share`).
- **Quorum.** Seats go to the largest pools, weighted by their share of the active stake, and a certificate needs
  `leiosQuorumStakeThreshold` (0.75) of it (cardano-ledger `State/LeiosCommittee.hs:58-93`; ouroboros-consensus
  `LeiosVoteState.hs:62`). Five equal pools reach it with any four.

- **A voting follower.** With `--follow-vote POOL` the follower also votes as pool POOL: the run's throwaway keys of
  that pool (VRF, KES, operational certificate, BLS) are copied into the run directory (`voter/`) and given to it
  with `--forge --start-as-non-producing-node --shelley-bls-key`, it listens on `VOTER_PORT`, which every reference
  node dials as a local root, so their LeiosNotify clients receive its votes, and pool POOL's reference node runs
  without its BLS key, so the follower is that seat's only voter. The judge requires a vote of the follower
  that its own vote state counted (`leiosVoteAcquired` with `connection` null) and a reference node counted too
  (`LeiosVoteAcquired` of its block's hash and seat): none cast is incomplete (CNF-2), none counted fails.
  A certificate is assembled when the tally first reaches the quorum, so it counts the follower's seat only if its
  vote was among the first; with `--quiet-pool` further pools run without their keys, the quorum needs the
  follower's seat, and every certificate on the chain must count it.
- **A forging follower.** With `--follow-forge POOL` the follower is pool POOL: it is given the same keys without
  `--start-as-non-producing-node`, so it forges and votes from its start, and pool POOL's reference node is not
  started at all. The reference nodes dial it as for `--follow-vote`, so they take its ranking blocks by ChainSync
  and BlockFetch, its endorser blocks by LeiosFetch and its votes by LeiosNotify. The load runs until its
  chain has kept a certifying block it forged and one that certifies an endorser block of its own
  (`forging_shown`), as well as the reference's certifying blocks, and at most `--forge-seconds` if given, after which the
  nodes run on to the judge as they do otherwise (`load_end`); it also ends when its transactions run out.
  The judge (`forging_verdict`) requires, on the chain every reference node holds, one of its Dijkstra ranking blocks, one that announces an endorser block it forged, and one of its
  certifying blocks, besides a vote acquired; none forged of a kind is incomplete, forged and not there fails. Each
  endorser block it forged that the chain announces must be acquired, body and closure, by every reference node at
  its point, and by each one with a BLS key either validated and voted for, as announced by the follower's block,
  or not voted for for a reason of the node's own (`eb_outcomes`, `REFERENCE_REASONS`); the closure of each of them
  the child of the follower's announcing block certifies must be in every reference node's LeiosDB, which drops an
  uncertified endorser block's closure. None of them certified is
  incomplete (CNF-2) where no reference node found any certifiable (`LeiosAdaptiveEb`'s `certifiable`: the next
  block came inside the certification gap) or no voter held a seat yet, and fails where one was.
  The certifying blocks `--certificates` asks for are counted in the reference nodes' own logs
  (`reference_certifying`), so the follower's on the chain never stand in for them; fewer is incomplete.

- **A restart on the whole database.** With `--snapshot-restart` the follower, a forging one once its chain has kept
  an announcing and a certifying block it forged (`kept_leios_blocks`), is stopped and started again on its database
  and its endorser-block store. The judge
  (`snapshot_restart_verdict`) requires a snapshot of a Dijkstra state restored, the chain resumed whole, blocks
  followed after that and, of a forging follower, a block it forged after the restart on every reference node's chain.

The judge (`judge`) reads each node's ImmutableDB after the nodes stop, and requires on the chain every node holds:
an RB that announces an EB, and a certifying RB whose parent is the announcing RB; every node applied that block
(it is in its immutable chain), and every node's LeiosDB holds the certified EB's closure. The votes come from the
nodes' logs (`LeiosVoted`) and from the certificate's signer bits. Adaptive endorsements stay on as on the testnet:
while every seat votes the margin is kept and the EB capacity is not scaled
(`LeiosAdaptiveEndorsements.hs:129-152, 252-279`).
"""
import contextlib
import decimal
import json
import math
import pathlib
import shutil
import sqlite3
import subprocess
import tempfile
import time
from .. import cborspan
from ..cluster import claim_run_dir
from ..dijkstra import (BASE_PORT, BLOCK_TAG_ERA, IMAGE_CONFIG, LEIOS_IMAGE, START_LEAD, blake2b_256, dijkstra_plan,
                        header_hashed_bytes, make_network, running_reference, socket, split_chunk, start_nodes,
                        start_reference, tip, tx_spent, verify_reference_image)
from ..load import submission_outcomes, submit_all_script
from ..util import ENV, MAGIC, SINGLE_FOLLOWER, data_root, docker, in_ref, put_file, read_json, read_log, ref
from .. import leios_traces
from . import leios_follow

CLI = "cardano-cli dijkstra"
LEIOS_PERIODS = ("leiosAnnouncementPeriodLength", "leiosVotePeriodLength", "leiosDiffusionPeriodLength")
LOAD = "/work/leios-load"
TX = "/work/tx"
# the fixed part of a block body the RB capacity leaves out (`fixedBlockBodyOverhead`, Mempool.hs:207-208)
FIXED_BLOCK_BODY_OVERHEAD = 1024
# metadata strings of 64 bytes, the most a transaction metadatum string holds; each costs 66 bytes
METADATUM = "leios-traffic padding for one ranking block overflow, 64 bytes.."
# the port a voting follower (`--follow-vote`) listens on, in the reference container's network namespace
VOTER_PORT = BASE_PORT + 100
# the pool's files the voting follower is given (`follower.py`)
VOTER_FILES = ("vrf.skey", "kes.skey", "opcert.cert", "bls.skey")
FAN_OUT_LOVELACE = 5_000_000
FAN_OUT_PER_TX = 200
# KIND names of the traces the judge counts (LeiosDemoTypes.hs:2037-2083, 2135)
TRACE_KINDS = ("LeiosBlockForged", "LeiosBlockAnnounced", "LeiosVoted", "LeiosVoteAcquired", "LeiosCertified",
               "LeiosBlockCertified", "LeiosCertifiedAndAnnounced", "LeiosNotVoted", "LeiosInvalidCertificate")

# The kinds of a reference node's traces of one endorser block (`ebHash` in the trace's data) that judge a forging
# follower's (`eb_outcomes`): its body and its closure acquired, its closure validated, a vote for it or why none,
# and the adaptive endorsements' sample of it (cardano-node 2d43d1c5's renderings of ouroboros-consensus a65b396b
# `TraceLeiosVoting`, `Ouroboros/Consensus/Leios/Voting.hs:152-166`, and `TraceLeiosAdaptiveEb`,
# `Ouroboros/Consensus/Leios/AdaptiveEndorsements.hs:92-101`).
EB_TRACE_KINDS = ("LeiosBlockAcquired", "LeiosBlockTxsAcquired", "LeiosEbValidated", "LeiosVoted", "LeiosNotVoted",
                  "LeiosAdaptiveEb")

# Why a reference node did not vote for an endorser block (`NotVotedReason`, ouroboros-consensus a65b396b
# `Ouroboros/Consensus/Leios/Voting.hs:168-198`, traced as its constructor's `show`), where the reason is the node's
# own and says nothing against the endorser block or its forger: no ledger view or no seat, an announcement accepted
# late or not at all, a tip that no longer announces it, a window that closed first, a vote the vote state did not
# add, or a round moved on. The rest indict a forging follower's endorser block: `EbInvalid` (it does not apply),
# `Equivocated` (its forger announced another in its election), `BodyUnavailable` and `TxsUnavailable` (its body or
# closure did not reach the node in time to vote).
REFERENCE_REASONS = ("NoLeiosLedgerView", "NotOnCommittee", "NotAccepted", "AnnouncedLate", "TipDoesNotAnnounce",
                     "TooLate", "VoteNotAdded", "Superseded")

# The reasons for no vote that say no committee was seated to vote at all: before the committee's epoch, a next block
# late enough to certify an endorser block still makes no certificate.
NO_COMMITTEE_REASONS = ("NoLeiosLedgerView", "NotOnCommittee")


def dijkstra_spec(image_dijkstra, image_slot_length, slot_length):
    """The `--spec-dijkstra` input: the testnet's Dijkstra genesis with its Leios periods (milliseconds) scaled by
    the ratio of the cluster's slot length to the testnet's, so that every period is the same number of slots."""
    scale = slot_length / image_slot_length
    return {**image_dijkstra, **{k: round(image_dijkstra[k] * scale) for k in LEIOS_PERIODS}}


def egress_poll_interval(args):
    """The configuration's `EgressPollInterval` (seconds) with `--egress-poll-interval`, for every node of the run."""
    seconds = getattr(args, "egress_poll_interval", None)
    return {} if seconds is None else {"EgressPollInterval": seconds}


def certification_gap(spec, slot_length):
    """Slots from an announcement to the first block that may certify it: `3 announcement + vote + diffusion`,
    rounded up to whole slots of the slot length's whole milliseconds, as `minCertificationSlot` takes them
    (ouroboros-consensus e77b540d `Leios/Types.hs:593-611`; `slotLengthToMillisec` truncates, cardano-base 0e095885
    `cardano-slotting/src/Cardano/Slotting/Time.hs:156-165`), of the decimal the genesis file holds."""
    announcement, vote, diffusion = (spec[k] for k in LEIOS_PERIODS)
    slot_ms = int(decimal.Decimal(str(slot_length)) * 1000)
    return -(-(3 * announcement + vote + diffusion) // slot_ms)


def announcement_age_limits(spec):
    """The nodes' `LeiosAnnouncementAgeLimits`, in seconds, for a chain faster than the testnet's, whose defaults are
    300 and 600. An announcement is relayed for one and a half times what its votes are, `3 announcement + vote +
    diffusion` from the slot's onset, and no longer, as a peer refuses one older than its immutable tip, which on a
    fast chain is seconds old; a peer accepts it for five seconds more, for the second between two prunings, the
    clocks and the delivery (ouroboros-consensus ee9649b0
    `MiniProtocol/LeiosNotify/Client/Announcements/Validation.hs:253-258, 401-436`)."""
    announcement, vote, diffusion = (spec[k] for k in LEIOS_PERIODS)
    send = round(1.5 * (3 * announcement + vote + diffusion) / 1000, 3)
    return {"LeiosAnnouncementAgeLimits": {"Send": send, "Receive": round(send + 5, 3)}}


def certifiable_share(active_slots_coeff, gap):
    """The chance that an RB's child comes `gap` or more slots after it: no leader in the `gap - 1` slots between.
    With all stake active, a slot has a leader with probability f."""
    return (1 - active_slots_coeff) ** (gap - 1)


# The cardano-node revisions of the devnet images and their pinned Dijkstra EPOCH order.
# Before ledger 7e72138b the non-retiring pools adopt future parameters before SNAP
# (e.g. fa5547e6 Dijkstra/Rules/Epoch.hs:169-171,234-239). Final W49 runs POOLUPDATE after SNAP
# (7e72138b Epoch.hs:257-271), and so do rc-2026w50 (df9c5805 Epoch.hs:234-257) and rc-2026w51
# (8261c3ff Epoch.hs:235-250) and cardano-node 12.0.0 and 12.0.1 (89d02d31 Epoch.hs:233-258). SNAP rotates the previous mark into set (Dijkstra/Rules/Snap.hs:140-146).
REGISTRATION_TO_COMMITTEE = {
    "b004fe0c50913dcdaa827a98e68a43d0ccce152a": 2,
    "b9c1dbea7dd2affa4fe06403720c09ffcdcc2c13": 2,
    "8a33f46f1a21b82190ddd90c566f47f668e03faf": 2,
    "2570ee812fa2b9b604d09c09d0b75f2257ea2ae8": 2,
    "78843ec2cf0b43fd323387224c60df66acc636c5": 2,
    "2d43d1c55d653dcdea665f638d24bc5a5349391a": 3,
    "abef1282d116c90edf22b16b859412eb19dc345d": 3,
    "644be6202a64dda12d2d622b90a712af0aeccc6d": 3,
    "d9ee5c7aae585c611c1f16111da100955451b998": 3,
    "3d11801b2dbec354dfcd66943981f553a6b0093b": 3,
}


# Whether the reference node of a revision traces the adaptive endorsements' samples (`LeiosAdaptiveEb`), which say
# whether a block came late enough to certify the endorser block its parent announced. rc-2026w50 (abef1282) wires a
# null tracer there (`Cardano/Node/Tracing/Tracers.hs:492-493`); the judge then reads that from the chain
# (`leios_traces.certifiable_by_chain`), by the same rule. rc-2026w51 (644be620) traces the samples again
# (`Tracers.hs:395-399, 496-497`). cardano-node 12.0.0 (d9ee5c7a) and 12.0.1
# (3d11801b), of the same sources, have no adaptive endorsements, so none to trace.
CHAIN_CERTIFIABILITY = ("abef1282d116c90edf22b16b859412eb19dc345d", "d9ee5c7aae585c611c1f16111da100955451b998",
                        "3d11801b2dbec354dfcd66943981f553a6b0093b")
SAMPLES_ADAPTIVE_ENDORSEMENTS = {revision: revision not in CHAIN_CERTIFIABILITY
                                 for revision in REGISTRATION_TO_COMMITTEE}


def samples_adaptive_endorsements(revision):
    """Whether the reference node of `revision` traces `LeiosAdaptiveEb` (`SAMPLES_ADAPTIVE_ENDORSEMENTS`)."""
    if not isinstance(revision, str) or revision not in SAMPLES_ADAPTIVE_ENDORSEMENTS:
        raise SystemExit(f"INCOMPLETE: unknown adaptive-endorsement tracing of reference node revision {revision!r}")
    return SAMPLES_ADAPTIVE_ENDORSEMENTS[revision]


def committee_delay(revision):
    """Epoch boundaries before an existing pool's fresh BLS key reaches the active committee."""
    if not isinstance(revision, str) or revision not in REGISTRATION_TO_COMMITTEE:
        raise SystemExit(f"INCOMPLETE: unknown committee seating order for reference node revision {revision!r}")
    return REGISTRATION_TO_COMMITTEE[revision]


def rb_capacity(protocol_parameters):
    """Bytes of transactions one RB holds (`txsMaxBytes`, Mempool.hs:433-443)."""
    return protocol_parameters["maxBlockBodySize"] - FIXED_BLOCK_BODY_OVERHEAD


def padding_metadata(tx_bytes):
    """Transaction metadata under label 674 that brings a one-input, one-output transaction to about `tx_bytes`."""
    count = max(1, (tx_bytes - 400) // (len(METADATUM) + 2))
    return {"674": {"msg": [METADATUM] * count}}


def wave_size(mempool_bytes, target_bytes, tx_bytes, left):
    """How many load transactions to submit so that the mempool holds `target_bytes`, at most `left`."""
    if mempool_bytes >= target_bytes:
        return 0
    return min(left, -(-(target_bytes - mempool_bytes) // tx_bytes))


def bls_keygen_command(pool):
    p = f"{ENV}/pools-keys/pool{pool}"
    return f"{CLI} node key-gen-BLS --verification-key-file {p}/bls.vkey --signing-key-file {p}/bls.skey"


def undelegated_pool_keys_command(pool):
    """The cold, VRF, reward and BLS keys of pool `pool`, one the genesis does not hold and nobody delegates to, under
    the names the genesis pools' have."""
    p = f"{ENV}/pools-keys/pool{pool}"
    return (f"mkdir -p {p} && {CLI} node key-gen --cold-verification-key-file {p}/cold.vkey "
            f"--cold-signing-key-file {p}/cold.skey --operational-certificate-issue-counter-file {p}/opcert.counter && "
            f"{CLI} node key-gen-VRF --verification-key-file {p}/vrf.vkey --signing-key-file {p}/vrf.skey && "
            f"{CLI} stake-address key-gen --verification-key-file {p}/staking-reward.vkey "
            f"--signing-key-file {p}/staking-reward.skey && {bls_keygen_command(pool)}")


def registration_certificate_command(pool, cost, margin):
    """The Dijkstra re-registration of genesis pool `pool` with its own cold, VRF and reward keys, the protocol's
    minimum cost and margin, and the proof of possession the CLI derives from its BLS signing key."""
    p = f"{ENV}/pools-keys/pool{pool}"
    return (f"{CLI} stake-pool registration-certificate --testnet-magic {MAGIC} --pool-pledge 0 "
            f"--pool-cost {cost} --pool-margin {margin} --cold-verification-key-file {p}/cold.vkey "
            f"--vrf-verification-key-file {p}/vrf.vkey --pool-reward-account-verification-key-file "
            f"{p}/staking-reward.vkey --pool-owner-stake-verification-key-file {p}/staking-reward.vkey "
            f"--bls-signing-key-file {p}/bls.skey --out-file {TX}/pool{pool}.cert")


def registration_tx_command(pools, txin, address):
    """One transaction with every pool's re-registration, witnessed by the funding key and each pool's cold and
    reward keys; prints its id. Its only output is the change, `<id>#0`."""
    net = f"--testnet-magic {MAGIC} --socket-path {socket()}"
    certs = " ".join(f"--certificate-file {TX}/pool{n}.cert" for n in range(1, pools + 1))
    keys = " ".join(f"--signing-key-file {ENV}/pools-keys/pool{n}/{k}.skey"
                    for n in range(1, pools + 1) for k in ("cold", "staking-reward"))
    return (f"{CLI} transaction build {net} --tx-in {txin} --change-address {address} {certs} "
            f"--witness-override {1 + 2 * pools} --out-file {TX}/register.body && "
            f"{CLI} transaction sign --tx-body-file {TX}/register.body --signing-key-file "
            f"{ENV}/utxo-keys/utxo1/utxo.skey {keys} --testnet-magic {MAGIC} --out-file {TX}/register.tx && "
            f"{CLI} transaction submit {net} --tx-file {TX}/register.tx && "
            f"{CLI} transaction txid --output-text --tx-file {TX}/register.tx")


def fan_out_plan(total, per_tx):
    """The output counts of the chained fan-out transactions that fund `total` load transactions, at most `per_tx`
    each (a fan-out of 200 outputs stays inside the 16,384-byte `maxTxSize`)."""
    return [min(per_tx, total - start) for start in range(0, total, per_tx)]


def fan_out_command(index, txin, value, address, outputs, fee):
    """Build offline and sign fan-out `index`: `outputs` outputs of `FAN_OUT_LOVELACE`, then the change, from `txin`
    holding `value`; prints its id."""
    change = value - outputs * FAN_OUT_LOVELACE - fee
    if change < FAN_OUT_LOVELACE:
        raise ValueError(f"fan-out {index}: {value} lovelace cannot fund {outputs} outputs and the fee")
    body, signed = f"{TX}/fan{index}.body", f"{TX}/fan{index}.tx"
    outs = " ".join(f"--tx-out {address}+{FAN_OUT_LOVELACE}" for _ in range(outputs))
    return (f"{CLI} transaction build-raw --tx-in {txin} {outs} --tx-out {address}+{change} --fee {fee} "
            f"--out-file {body} && {CLI} transaction sign --tx-body-file {body} --signing-key-file "
            f"{ENV}/utxo-keys/utxo1/utxo.skey --testnet-magic {MAGIC} --out-file {signed} && "
            f"{CLI} transaction txid --output-text --tx-file {signed}"), change


def load_txs_script(address, fee, inputs=f"{LOAD}/inputs"):
    """A shell script that builds offline and signs one load transaction per line `<index> <txin>` of
    `inputs` (`LOAD/inputs`): `LOAD/t<index>.tx` spends the fan-out output `txin`."""
    return (f"while read i txin; do {CLI} transaction build-raw --tx-in $txin "
            f"--tx-out {address}+{FAN_OUT_LOVELACE - fee} --fee {fee} --metadata-json-file {LOAD}/meta.json "
            f"--out-file {LOAD}/t$i.body && {CLI} transaction sign --tx-body-file {LOAD}/t$i.body "
            f"--signing-key-file {ENV}/utxo-keys/utxo1/utxo.skey --testnet-magic {MAGIC} --out-file {LOAD}/t$i.tx "
            f"|| exit 1; done < {inputs}")


# ---------------------------------------------------------------- the chain

def _simple(raw, span):
    """The value of a CBOR simple item: True, False or None (null)."""
    major, value, _ = cborspan.head(raw, span[0])
    if major != 7 or value not in (20, 21, 22):
        raise cborspan.Malformed(f"not a boolean or null at {span[0]}")
    return {20: False, 21: True, 22: None}[value]


def _is_null(raw, span):
    major, value, _ = cborspan.head(raw, span[0])
    return major == 7 and value == 22


def describe_leios_block(raw):
    """{era, blockNo, slot, hash, prevHash, announces, ebSize, certifies, signers} of one `[tag, block]` of the
    ImmutableDB. A Dijkstra header body has 12 fields, the last two `block_body_contains_leios_cert` and
    `eb_references_announcement = [eb_hash, eb_size] / nil`; its block body is
    `[transactions, leios_certificate / nil, peras_certificate / nil]` with `leios_certificate = [signers, signature]`
    (cardano-ledger cf400247 `eras/dijkstra/impl/cddl/data/dijkstra.cddl:59-117, 942-947`). A Dijkstra block's hash
    is the digest of its header body's original bytes and its raw KES signature, not of the whole header
    (`header_hashed_bytes` of `devnet/dijkstra.py`, the capture's rule). `signers` counts the
    certificate's set signer bits, and `signerSeats` lists their seats: seat `i` is bit `7 - i mod 8` of byte
    `i / 8` (`bitFieldMembers`, cardano-base c1e1ed8d `cardano-crypto-leios/src/Cardano/Crypto/Leios.hs:332-340`)."""
    tag_span, block_span = cborspan.children(raw, 0)
    tag = cborspan.head(raw, tag_span[0])[1]
    era = BLOCK_TAG_ERA.get(tag)
    if era is None:
        raise ValueError(f"block tag {tag} is neither Conway nor Dijkstra")
    header, body = cborspan.children(raw, block_span[0])[:2]
    body_span = cborspan.children(raw, header[0])[0]
    header_body = cborspan.children(raw, body_span[0])
    prev = None if _is_null(raw, header_body[2]) else cborspan.payload(raw, header_body[2]).hex()
    described = {"era": era, "blockNo": cborspan.head(raw, header_body[0][0])[1],
                 "slot": cborspan.head(raw, header_body[1][0])[1], "hash": blake2b_256(raw[header[0]:header[1]]),
                 "prevHash": prev, "announces": None, "ebSize": None, "certifies": False, "signers": None,
                 "signerSeats": None}
    if era != "dijkstra":
        return described
    if len(header_body) != 12:
        raise ValueError(f"a Dijkstra header body of {len(header_body)} fields, not 12")
    described["hash"] = blake2b_256(header_hashed_bytes(raw, header, era))
    claims_cert = _simple(raw, header_body[10])
    if not _is_null(raw, header_body[11]):
        eb_hash, eb_size = cborspan.children(raw, header_body[11][0])
        described["announces"] = cborspan.payload(raw, eb_hash).hex()
        described["ebSize"] = cborspan.head(raw, eb_size[0])[1]
    cert = cborspan.children(raw, body[0])[1]
    has_cert = not _is_null(raw, cert)
    if claims_cert != has_cert:
        raise ValueError(f"block {described['blockNo']}: the header says leios cert {claims_cert}, the body {has_cert}")
    if has_cert:
        signers = cborspan.payload(raw, cborspan.children(raw, cert[0])[0])
        described["certifies"] = True
        described["signers"] = sum(bin(b).count("1") for b in signers)
        described["signerSeats"] = signer_seats(signers)
    return described


def signer_seats(bitfield):
    """The seats a certificate's signer bitfield sets, ascending: seat `i` is bit `7 - i mod 8` of byte `i / 8`."""
    return [i for i in range(len(bitfield) * 8) if bitfield[i // 8] & (0x80 >> (i % 8))]


def common_chain(chains):
    """The part of the nodes' immutable chains ({node: [described block]}) that every node holds: the longest one's
    prefix of the shortest one's length (the judge requires each chain to be a prefix of the longest)."""
    longest = max((chains[n] for n in sorted(chains)), key=len, default=[])
    return longest[:min((len(c) for c in chains.values()), default=0)]


def judge(chains, closures=None, kinds=None, certificates=1):
    """The verdict on the nodes' immutable chains ({node: [describe_leios_block]}), the EB closures each node's
    LeiosDB holds ({node: set of (slot, EB hash)}, `leios_closures`) and the trace counts of each node's log ({node: {kind: n}}).

    It passes when the chains agree (each is a prefix of the longest), and the part every node holds has an RB that
    announces an EB and at least `certificates` certifying RBs whose parent is an announcing RB; with `closures`,
    every node holds each certified EB's closure; with `kinds`, some node voted."""
    problems = []
    order = sorted(chains)
    longest = max((chains[n] for n in order), key=len, default=[])
    for n in order:
        if [b["hash"] for b in chains[n]] != [b["hash"] for b in longest[:len(chains[n])]]:
            problems.append(f"node {n}'s immutable chain is not a prefix of the longest")
    common = common_chain(chains)
    by_hash = {b["hash"]: b for b in common}
    announcing = [b for b in common if b["announces"]]
    certifying = [b for b in common if b["certifies"]]
    certified = []
    for b in certifying:
        parent = by_hash.get(b["prevHash"])
        if parent is None or not parent["announces"]:
            problems.append(f"certifying block {b['blockNo']} does not extend an announcing block")
            continue
        certified.append({"certifyingBlock": b["blockNo"], "slot": b["slot"], "hash": b["hash"],
                          "announcingBlock": parent["blockNo"], "announcingSlot": parent["slot"],
                          "gapSlots": b["slot"] - parent["slot"], "eb": parent["announces"],
                          "ebSize": parent["ebSize"], "signers": b["signers"]})
    if not announcing:
        problems.append("no block every node holds announces an endorser block")
    if not certified:
        problems.append("no block every node holds certifies an endorser block")
    elif len(certified) < certificates:
        problems.append(f"{len(certified)} blocks every node holds certify an endorser block, fewer than the "
                        f"{certificates} asked for")
    if closures is not None:
        for c in certified:
            missing = [n for n in order if (c["announcingSlot"], c["eb"]) not in closures.get(n, set())]
            if missing:
                problems.append(f"the closure of certified EB {c['eb'][:16]} of slot {c['announcingSlot']} is not in "
                                f"the LeiosDB of nodes {missing}")
    votes = None
    if kinds is not None:
        votes = sum(k.get("LeiosVoted", 0) for k in kinds.values())
        if not votes:
            problems.append("no node voted")
    dijkstra = [b for b in common if b["era"] == "dijkstra"]
    return {"pass": not problems, "problems": problems, "commonBlocks": len(common),
            "dijkstraBlocks": len(dijkstra), "announcingBlocks": len(announcing),
            "certifyingBlocks": len(certified), "certified": certified, "votesCast": votes,
            "certificateSigners": sum(c["signers"] for c in certified)}


def trace_kinds(lines, translating):
    """{kind: count} of the Leios traces among the node's JSON log lines (`data.kind`), and the reasons of
    `LeiosNotVoted`, rc-2026w50's read as rc-2026w49's where `translating` (`leios_traces.translates`); lines that are
    not JSON objects are skipped."""
    kinds, reasons = {}, {}
    for _, data in leios_traces.events(lines, translating):
        kind = data.get("kind")
        if kind in TRACE_KINDS:
            kinds[kind] = kinds.get(kind, 0) + 1
            if kind == "LeiosNotVoted":
                reason = str(data.get("reason"))
                reasons[reason] = reasons.get(reason, 0) + 1
    return kinds, reasons


# one pass over every node's log for the kinds that show progress, as `uniq -c` lines
# the reference nodes' `TraceLeiosBlockCertified` lines (`LeiosDemoTypes.hs:1660, 2042-2048` at ouroboros-consensus
# 2416493b): the slot of each certifying block a node forged, and the endorser block it certifies; rc-2026w50's
# certifying forges (`certifiedEndorserBlock` of `TraceForgedBlock`, `leios_traces`)
CERTIFIED_COMMAND = "grep -h '\"LeiosBlockCertified\"\\|\"certifiedEndorserBlock\"' /work/node*.log || true"


def eb_outcomes(lines, translating):
    """{(ebSlot, ebHash): outcome} of a reference node's traces of each endorser block, by its point
    (`EB_TRACE_KINDS`), as the same body may be announced again at another slot: `acquired` and `txsAcquired`, its
    body and its closure acquired; `validated`, its closure validated; `votedFor`, the announcing blocks it voted for
    the endorser block of (`vote.rbHash`); `notVoted`, the constructors of the reasons it gave for no vote
    (`REFERENCE_REASONS`); and `certifiable`, whether a sample of the adaptive endorsements found the next block late
    enough to certify it. rc-2026w50's traces are read as rc-2026w49's where `translating`. Lines that are not JSON
    objects are skipped."""
    outcomes = {}
    for _, data in leios_traces.events(lines, translating):
        if data.get("kind") not in EB_TRACE_KINDS or "ebHash" not in data:
            continue
        o = outcomes.setdefault((data.get("ebSlot"), data["ebHash"]),
                                {"acquired": False, "txsAcquired": False, "validated": False, "votedFor": set(),
                                 "notVoted": [], "certifiable": False})
        kind = data["kind"]
        if kind == "LeiosBlockAcquired":
            o["acquired"] = True
        elif kind == "LeiosBlockTxsAcquired":
            o["txsAcquired"] = True
        elif kind == "LeiosEbValidated":
            o["validated"] = True
        elif kind == "LeiosVoted" and isinstance(data.get("vote"), dict):
            o["votedFor"].add(data["vote"].get("rbHash"))
        elif kind == "LeiosNotVoted":
            o["notVoted"].append(str(data.get("reason")).split(" ")[0])
        elif kind == "LeiosAdaptiveEb":
            o["certifiable"] = o["certifiable"] or data.get("certifiable") is True
    return outcomes


def eb_problems(block, outcomes, voters):
    """Why the reference nodes' traces ({node: eb_outcomes}) fail the endorser block the follower's ranking block
    `block` announces, at its point (the block's slot, its election's): a node that did not acquire its body or its
    closure; or one of `voters`, the nodes that hold a BLS key, that gave a reason for no vote that indicts the
    endorser block, or that neither validated it and voted for it, for this announcing block, nor gave a reason of
    its own for no vote (`REFERENCE_REASONS`). A node with no key runs no voter, and traces neither."""
    eb, point = block["announces"], (block["slot"], block["announces"])
    problems = []
    for n in sorted(outcomes):
        o = outcomes[n].get(point)
        if o is None or not (o["acquired"] and o["txsAcquired"]):
            problems.append(f"reference node {n} did not acquire the body and the closure of the follower's endorser "
                            f"block {eb[:16]}")
            continue
        if n not in voters:
            continue
        indicting = [r for r in o["notVoted"] if r not in REFERENCE_REASONS]
        voted = o["validated"] and block["hash"] in o["votedFor"]
        if indicting:
            problems.append(f"reference node {n} did not vote for the follower's endorser block {eb[:16]}: "
                            f"{indicting}")
        elif not voted and not o["notVoted"]:
            problems.append(f"reference node {n} neither validated and voted for the follower's endorser block "
                            f"{eb[:16]} nor gave a reason of its own for no vote")
    return problems


def certified_blocks(lines, translating):
    """{atSlot: ebHash} of the reference nodes' `LeiosBlockCertified` lines, wherever in a line's object the trace's
    fields are, and, where `translating`, of rc-2026w50's certifying forges (`leios_traces`). `lines` is a sequence,
    read twice."""
    def find(value):
        if isinstance(value, dict):
            if value.get("kind") == "LeiosBlockCertified" and "atSlot" in value:
                return value
            return next((f for f in (find(v) for v in value.values()) if f is not None), None)
        return None
    found = {}
    for line in lines:
        try:
            trace = find(json.loads(line))
        except ValueError:
            continue
        if trace is not None:
            found[int(trace["atSlot"])] = trace.get("ebHash")
    # rc-2026w50's certifying forge (`TraceForgedBlock` with `certifiedEndorserBlock`), in rc-2026w49's rendering
    for _, data in leios_traces.events(lines, translating):
        if data.get("kind") == "LeiosBlockCertified" and data.get("atSlot") is not None:
            found[int(data["atSlot"])] = data.get("ebHash")
    return found


def certifying_forges(lines, translating):
    """{hash: ebHash} of the certifying blocks the reference nodes forged, each by its own hash, with the endorser
    block it certifies (`block` and `certifiedEndorserBlock` of `TraceForgedBlock`, ouroboros-consensus ea09ca5b
    `tracing/Ouroboros/Consensus/Tracing/Consensus.hs:1552-1567`): two pools may forge at one slot, and only one of
    the blocks is on the chain. The nodes before rc-2026w50 trace a certifying block's slot alone, so none of theirs
    is here."""
    return {data["block"]: data["certifiedEndorserBlock"] for _, data in leios_traces.events(lines, translating)
            if data.get("kind") == "TraceForgedBlock" and "block" in data and "certifiedEndorserBlock" in data}


def all_certifying(events, certifying):
    """`certifying` (`certifying_forges`) with the follower's own: its log names a certifying block's slot
    (`leiosBlockCertified`), at which it forged one block (`forged`)."""
    own = {e.get("atSlot"): e.get("ebHash") for e in events if e.get("event") == "leiosBlockCertified"}
    return {**certifying, **{e["hash"]: own[e["slot"]] for e in events
                             if e.get("event") == "forged" and "hash" in e and e.get("slot") in own}}


def certified_and_held(chain, events, certifying):
    """The endorser blocks, (slot, hash) of each, that a block of `chain` announces, the next one certifies, and the
    follower's log (`events`) says it holds the whole closure of: acquired from a peer (`leiosBlockTxsAcquired`) or
    forged. Its endorser-block store keeps these."""
    forges = all_certifying(events, certifying)
    held = ({(e.get("slot"), e.get("ebHash")) for e in events if e.get("event") == "leiosBlockTxsAcquired"} |
            {(e.get("slot"), e.get("hash")) for e in events if e.get("event") == "leiosBlockForged"})
    return [(b["slot"], forges[after["hash"]]) for b, after in zip(chain, chain[1:])
            if after["hash"] in forges and (b["slot"], forges[after["hash"]]) in held]


def restart_target(chain, certified, security_param):
    """The blocks of `chain` (the follower's) at a slot a reference node forged a certifying block at (`certified`)
    that are still within `security_param - 1` blocks of its tip (its tip itself at least), so not immutable even if
    its tip moves one block before it stops: a start on its database resumes them."""
    if not chain:
        return []
    tip = chain[-1]["blockNo"]
    return [b for b in chain if b["slot"] in certified and tip - b["blockNo"] < max(1, security_param - 1)]


def immutable_tip(events):
    """The block number of the immutable tip a start opened its database at (`immutableOpened`), or None."""
    opened = next((e for e in events if e.get("event") == "immutableOpened"), None)
    tip = (opened or {}).get("tip") or {}
    return tip.get("blockNo")


def immutable_slot(events):
    """The slot of the immutable tip a run's last copy to the immutable store left (`scheduledGC`, which follows each
    copy with its new tip's slot), or None if it copied nothing."""
    slots = [e["slot"] for e in events if e.get("event") == "scheduledGC" and e.get("slot") is not None]
    return max(slots) if slots else None


def restart_verdict(events, store, restart, reference):
    """What the follower's restart with its endorser-block store removed showed. `events` is its log after the
    restart, `store` its endorser-block store at the end, `restart` what the harness recorded (`logged`: the chain the
    first run selected, read from its closed log; `targets`: the certifying blocks within `k` of that chain's tip) and
    `reference` the chain every reference node holds. Each target must be one the start parked (it is in the
    `dropped` suffix of the logged chain above the immutable tip the start opened at, and `resumed + dropped` is that
    suffix's length), be selected again after the restart (an `extended` line of its hash), and certify an endorser
    block on the reference chain whose closure the store holds again, which only a fetch after the restart puts there;
    and the start must have forgotten a certifying block (`forgotLeiosCertBlocks`). The store removed holds no mark
    that the chain was checked against it, so the start checks every immutable block that carries a certificate and
    cuts the chain before the first whose endorser block the store lacks (`immutableIncomplete`), when the immutable
    chain holds one: that block must certify on the reference chain, and the selected-chain log, which starts above the
    immutable tip of the first run, then resumes nothing."""
    problems = []
    resumed = next((e for e in events if e.get("event") == "volatileResumed"), None)
    forgot = next((e for e in events if e.get("event") == "forgotLeiosCertBlocks"), None)
    cut = next((e for e in events if e.get("event") == "immutableIncomplete"), None)
    opened = immutable_tip(events)
    opened_tip = (next((e for e in events if e.get("event") == "immutableOpened"), None) or {}).get("tip") or {}
    opened_hash, opened_slot = opened_tip.get("hash"), opened_tip.get("slot")
    logged, targets = restart["logged"], restart["targets"]
    before = restart.get("immutable_slot")
    above = [b for b in logged if opened is not None and b["blockNo"] > opened]
    dropped = (resumed or {}).get("dropped", 0)
    suffix = above[len(above) - dropped:] if dropped else []
    parked = {b["hash"] for b in suffix}
    position = {b["hash"]: i for i, b in enumerate(reference)}
    certifies = lambda b: position.get(b["hash"]) is not None and reference[position[b["hash"]]]["certifies"]
    at_opened = next((b for b in logged if opened is not None and b["blockNo"] == opened), None)
    if resumed is None or opened is None:
        problems.append(f"the restart logged no volatileResumed or immutableOpened ({resumed}, {opened})")
    elif at_opened is not None and opened_hash != at_opened["hash"]:
        problems.append(f"the start opened at {opened_hash}, not at block {opened} of its chain ({at_opened['hash']})")
    elif cut is None and any(certifies(b) for b in logged if b["blockNo"] <= opened
                             or (before is not None and b["slot"] <= before)):
        problems.append(f"the start cut nothing, though the immutable chain (to block {opened} as it opened, to slot "
                        f"{before} as the first run left it) holds a certifying block whose endorser block the "
                        f"removed store lacks")
    elif cut is None and before is not None and (opened_slot is None or opened_slot < before):
        problems.append(f"the start opened at slot {opened_slot}, below the immutable tip the first run left at slot "
                        f"{before}, and cut nothing")
    elif cut is not None:
        # every certifying block fails against an empty store, so the cut is at the first of the logged chain, and
        # the start opened at the block before it
        block = cut.get("block") or {}
        first_certifying = next((b for b in logged if certifies(b)), None)
        if first_certifying is None or block.get("hash") != first_certifying["hash"]:
            problems.append(f"the start cut the immutable chain at {block}, not at the first certifying block of "
                            f"its chain ({first_certifying})")
        if block.get("blockNo") is None or opened != block["blockNo"] - 1:
            problems.append(f"the start opened at block {opened}, not at the one before its cut {block}")
        # the log holds at least every block the first run logged above its immutable tip
        least = len([b for b in logged if b["slot"] > before]) if before is not None else 1
        if resumed.get("resumed", 0) != 0 or not max(1, least) <= dropped <= len(above):
            problems.append(f"after its cut the restart resumed {resumed.get('resumed')} and dropped {dropped} "
                            f"blocks, of the {len(above)} its first run logged above the immutable tip {opened} "
                            f"({least} of them above the first run's at slot {before})")
    elif resumed.get("resumed", 0) + dropped != len(above):
        problems.append(f"the restart resumed {resumed.get('resumed')} and dropped {dropped} blocks of the "
                        f"{len(above)} its first run logged above the immutable tip {opened}")
    if not forgot or forgot.get("count", 0) == 0:
        problems.append(f"the restart forgot no certifying block (forgotLeiosCertBlocks {forgot})")
    again = {e["block"]["hash"] for e in events if e.get("event") == "extended"}
    # the replay stops at the first block whose closure is missing: the first dropped block is a certifying one,
    # unless the start cut the immutable chain, when the first dropped block is the first of the log
    first = suffix[0] if suffix and cut is None else None
    if first is not None and not (position.get(first["hash"]) is not None
                                  and reference[position[first["hash"]]]["certifies"]):
        problems.append(f"the start dropped from block {first['blockNo']} ({first['hash'][:16]}), which certifies "
                        f"nothing: the replay did not stop at a certifying block")
    for target in targets:
        h = target["hash"]
        if h not in parked:
            problems.append(f"target block {target['blockNo']} ({h[:16]}) is not among the blocks the start dropped")
        if h not in again:
            problems.append(f"target block {target['blockNo']} ({h[:16]}) was not selected again after the restart")
        i = position.get(h)
        block = reference[i] if i is not None else None
        parent = reference[i - 1] if i else None
        if block is None or not block["certifies"] or parent is None or parent["hash"] != block["prevHash"] \
                or not parent["announces"]:
            problems.append(f"target block {target['blockNo']} ({h[:16]}) is not a certifying block of the "
                            f"reference chain")
        elif (store.get((parent["slot"], parent["announces"])) or {}).get("closureTxs") is None:
            problems.append(f"the closure of {parent['announces']}, which target block {target['blockNo']} "
                            f"certifies, is not in the store after the restart")
    return {"verdict": "failed" if problems else "passed", "problems": problems, "resumed": resumed,
            "forgot": forgot, "immutableAt": opened, "cut": (cut or {}).get("block")}


def forged_since(events, restart):
    """Whether the follower forged a ranking block after its `restart` (`from`: how long its log was then)."""
    return any(e.get("event") == "forged" for e in events[restart["from"]:])


def snapshot_restart_verdict(events, reference, restart, store, dijkstra_slot, forging):
    """What a restart on the whole database (`--snapshot-restart`) showed. `events` is the follower's log after it,
    `reference` the chain every reference node holds, `restart` what `_reopen_follower` recorded (`logged`, the chain
    the first run selected; `stored`, the certified endorser blocks whose closure the stopped follower's store held,
    each with the number of its transactions and the digest of their bytes in order), `store`
    the final check of the store (`leios_follow.store_check`) and `dijkstra_slot` the first slot of Dijkstra.
    The start must have restored a snapshot of a Dijkstra state, resumed its chain without dropping or cutting a
    block, every block of it above the immutable tip it opened at, and followed a block of the reference chain after
    that. It must have kept its endorser-block store: every closure of `stored` is in the store at the end, with the
    same transactions in the same order, and the follower acquired none of them again, which is what a lost one looks
    like once a peer offered it. The one that the tip of `logged` certifies counts only if the reference chain kept
    that tip: the store may drop the endorser block of a fork. With `forging`, a block the follower forged after the restart must be on the
    reference chain; none forged is incomplete (CNF-2)."""
    problems, incomplete, logged, stored = [], [], restart["logged"], restart["stored"]
    first = lambda kind: next((e for e in events if e.get("event") == kind), None)  # noqa: E731
    restored, resumed, cut = first("snapshotRestored"), first("volatileResumed"), first("immutableIncomplete")
    anchor, opened = (restored or {}).get("anchor"), immutable_tip(events)
    if anchor is None:
        problems.append(f"the restart restored no snapshot of the chain ({restored})")
    elif anchor["slot"] < dijkstra_slot:
        problems.append(f"the restart restored a snapshot at slot {anchor['slot']}, before Dijkstra's first slot "
                        f"{dijkstra_slot}")
    elif (anchor["slot"], anchor["hash"]) not in {(b["slot"], b["hash"]) for b in logged}:
        problems.append(f"the restart restored a snapshot at {anchor}, which the first run's chain does not hold")
    if resumed is None or opened is None:
        problems.append(f"the restart logged no volatileResumed or no tip in immutableOpened ({resumed}, {opened})")
    else:
        above, dropped = [b for b in logged if b["blockNo"] > opened], resumed.get("dropped", 0)
        tip = first("immutableOpened")["tip"]
        same = next((b for b in logged if b["blockNo"] == opened), None)
        if same is None or any(tip.get(k) != same[k] for k in ("slot", "hash")):
            problems.append(f"the restart opened its immutable chain at {tip}, where the first run's chain has {same}")
        if dropped:
            problems.append(f"the restart dropped {dropped} blocks of its chain")
        if resumed.get("resumed", 0) + dropped != len(above):
            problems.append(f"the restart resumed {resumed.get('resumed')} and dropped {dropped} blocks of the "
                            f"{len(above)} its first run logged above the immutable tip {opened}")
    if cut is not None:
        problems.append(f"the restart cut its immutable chain at {cut.get('block')}")
    if not stored:
        problems.append("the follower was stopped with no certified endorser block in its store")
    again = {(e.get("slot"), e.get("ebHash")) for e in events
             if e.get("event") in ("leiosBlockAcquired", "leiosBlockTxsAcquired")}
    held, compared = {b["hash"] for b in reference}, 0
    forked = logged[-2]["slot"] if len(logged) > 1 and logged[-1]["hash"] not in held else None
    for (slot, eb), (transactions, digest) in stored.items():
        if slot == forked:
            continue
        compared += 1
        if (slot, eb) in again:
            problems.append(f"the follower acquired endorser block {eb[:16]} of slot {slot} again after its restart, "
                            "which its store held as it stopped")
        final = store.get((slot, eb)) or {}
        now = final.get("closureTxs")
        if now is None:
            problems.append(f"the closure of endorser block {eb[:16]} of slot {slot}, which the follower's store held "
                            "as it stopped, is not in it after the restart")
        elif now != transactions:
            problems.append(f"the closure of endorser block {eb[:16]} of slot {slot} in the follower's store had "
                            f"{transactions} transactions as it stopped, {now} after the restart")
        elif final.get("closureDigest") != digest:
            problems.append(f"the closure of endorser block {eb[:16]} of slot {slot} in the follower's store has "
                            "other transactions, or the same in another order, after the restart than as it stopped "
                            f"({digest}, {final.get('closureDigest')})")
    if stored and not compared:
        incomplete.append("the reference chain gave up the block that certified the only endorser block compared")
    after = [e["block"]["hash"] for e in events if e.get("event") == "extended"]
    if not any(h in held for h in after):
        problems.append(f"none of the {len(after)} blocks selected after the restart is on the reference chain")
    forged = [e["hash"] for e in events if e.get("event") == "forged" and "hash" in e]
    if forging and not forged:
        incomplete.append("the follower forged no block after its restart")
    elif forging and not any(h in held for h in forged):
        problems.append(f"none of the {len(forged)} blocks forged after the restart is on the reference chain")
    return {"verdict": "failed" if problems else "incomplete" if incomplete else "passed", "problems": problems,
            "incomplete": incomplete, "anchor": anchor, "immutableAt": opened, "resumed": resumed,
            "storedBefore": [[*point, *closure] for point, closure in stored.items()], "extendedAfter": len(after),
            "forgedAfter": len(forged), "forgedAfterOnChain": sum(1 for h in forged if h in held)}


# rc-2026w49's kinds, and rc-2026w50's of the same events (`leios_traces`): an endorser block forged, a certifying
# block forged (the field only such a `TraceForgedBlock` has) and a vote cast
KIND_COUNT_COMMAND = ("grep -ho '\"kind\":\"Leios\\(BlockForged\\|BlockCertified\\|Voted\\)\"\\|"
                      "\"kind\":\"\\(TraceForgedEndorserBlock\\|Voted\\)\"\\|\"certifiedEndorserBlock\"' /work/node*.log "
                      "| sort | uniq -c")
# rc-2026w50's counted matches by the rc-2026w49 kind they are
W50_KIND_COUNTED = {'"kind":"TraceForgedEndorserBlock"': "LeiosBlockForged",
                    '"certifiedEndorserBlock"': "LeiosBlockCertified", '"kind":"Voted"': "LeiosVoted"}


def follower_votes(events):
    """{(rbHash, voterId)} of the follower's own votes that its vote state counted: its `leiosVoteAcquired` lines with
    `connection` null. Only such a vote is relayed. `leiosVoted` is written once a vote is decided, before the vote
    state is asked (ouroboros-consensus e77b540d `castVote`, `Voting.hs:397-406`), so a vote it did not add, which
    no reference node can count, has that line too."""
    return {(e["rbHash"], e["seat"]) for e in events
            if e.get("event") == "leiosVoteAcquired" and "connection" in e and e["connection"] is None
            and "rbHash" in e and "seat" in e}


def acquired_votes(lines, votes, translating):
    """How many of `votes` ({(rbHash, voterId)}) a reference node's log shows counted (`LeiosVoteAcquired`, which
    the node traces once per vote it counts, ouroboros-consensus 2416493b `NodeToNode.hs:745-766`)."""
    seen = set()
    for _, data in leios_traces.events(lines, translating):
        if data.get("kind") == "LeiosVoteAcquired" and isinstance(data.get("vote"), dict):
            key = (data["vote"].get("rbHash"), data["vote"].get("voterId"))
            if key in votes:
                seen.add(key)
    return len(seen)


def certified_with(chain, seats):
    """How many certificates of `chain` (described blocks) count one of `seats` among their signers."""
    return sum(1 for b in chain if b.get("certifies") and set(b.get("signerSeats") or ()) & set(seats))


def voting_verdict(cast, acquired, certificates=0, with_seat=0, needed=False):
    """The verdict on a voting follower: incomplete without a vote of its own (CNF-2), failed when no reference node
    counted one. A certificate is assembled once the tally first reaches the quorum (`addVote`,
    ouroboros-consensus 2416493b `LeiosVoteState.hs:198-223`), so the follower's seat is in it only when its vote
    came before the quorum or was needed for it. With `needed` (quiet pools leave no quorum without the follower's
    seat), a certificate on the chain that does not count it fails, and no certificate is incomplete; otherwise the
    certificates are only reported."""
    if not cast:
        return {"verdict": "incomplete", "problems": ["the follower cast no vote"]}
    if not any(acquired.values()):
        return {"verdict": "failed", "problems": [f"no reference node counted any of the follower's {len(cast)} votes"]}
    if needed and with_seat < certificates:
        return {"verdict": "failed",
                "problems": [f"{certificates - with_seat} of {certificates} certificates do not count the follower's seat"]}
    if needed and certificates == 0:
        return {"verdict": "incomplete", "problems": ["no certificate on the chain, which needs the follower's seat"]}
    return {"verdict": "passed", "problems": []}


# the follower's own lines a forging pool is judged by (`EventKind.scala`: `Forged`, the forge loop's Leios kinds)
SCARAB_FORGE_EVENTS = ("forged", "leiosBlockForged", "leiosBlockAnnounced", "leiosBlockCertified",
                       "leiosCertifiedAndAnnounced", "leiosVoted")


def scarab_counts(events):
    """{event: count} of the follower's forging lines (`SCARAB_FORGE_EVENTS`)."""
    counts = {}
    for e in events:
        if e.get("event") in SCARAB_FORGE_EVENTS:
            counts[e["event"]] = counts.get(e["event"], 0) + 1
    return counts


def kept_leios_blocks(events):
    """Whether the chain the follower's log selected holds, below another block, both an announcing and a certifying
    block the follower forged. `forging_verdict` requires one of each on the reference nodes' chain, and a block just
    forged may still lose its height to another pool's."""
    kept = {b["hash"] for b in leios_follow.selected_chain(events)[:-1]}
    slots = {e["slot"] for e in events if e.get("event") == "forged" and e.get("hash") in kept}
    return (any(e.get("event") == "leiosBlockForged" and e.get("slot") in slots for e in events) and
            any(e.get("event") == "leiosBlockCertified" and e.get("atSlot") in slots for e in events))


def forging_shown(events, certifying):
    """Whether the chain the follower's log selected holds, below another block, a certifying block the follower
    forged, and a block of its own whose endorser block the next block certifies: what `forging_verdict` needs of a
    pass. `certifying` is the reference nodes' certifying forges by block hash (`certifying_forges`); the follower's
    are in its log."""
    kept, forges = leios_follow.selected_chain(events)[:-1], all_certifying(events, certifying)
    ours = {e["hash"] for e in events if e.get("event") == "forged" and "hash" in e}
    announced = {(e.get("slot"), e.get("hash")) for e in events if e.get("event") == "leiosBlockForged"}
    return (any(b["hash"] in ours and b["hash"] in forges for b in kept) and
            any(b["hash"] in ours and after["hash"] in forges and (b["slot"], forges[after["hash"]]) in announced
                for b, after in zip(kept, kept[1:])))


def load_limit(args, now, deadline):
    """When the load ends at the latest: the run's `deadline`, and with `--follow-forge` and `--forge-seconds` that
    long after `now`, which leaves the rest of the run's time to the judge."""
    seconds = None if getattr(args, "follow_forge", None) is None else args.forge_seconds
    return deadline if seconds is None else min(deadline, now + seconds)


def forged_enough(args, events, certifying):
    """Whether a forging follower's log shows enough for the load to end: `forging_shown`, or for `leios-elections`
    (`judges_votes`), which judges votes at a slot coefficient that seldom leaves room for a certificate,
    `kept_leios_blocks`. `certifying` reads the reference nodes' certifying forges, where they are needed."""
    return kept_leios_blocks(events) if getattr(args, "judges_votes", False) else forging_shown(events, certifying())


def load_end(shown, out_of_time, transactions_left, restart_pending):
    """Why the load ends, or None while it goes on. It ends once the nodes' logs have `shown` what the run is for, at
    its limit of time (`load_limit`), or with no transaction left; a restart still to come (`restart_pending`, called
    only where it decides) holds back the first and the last. The verdict is the judge's in every case."""
    if out_of_time:
        return "the load's time limit"
    if (shown or not transactions_left) and not restart_pending():
        return "shown" if shown else "no transactions left"
    return None


def reference_certifying(kinds, certificates):
    """The verdict on the certifying blocks the reference nodes forged, from their final logs ({node: {kind: n}},
    `trace_kinds`): each forged one is a `LeiosBlockCertified` of its forger's log, which a follower's log is not
    among. Fewer than `certificates` is incomplete (CNF-2): the load or the time ran out first, and the run did not
    show what it was asked to."""
    forged = sum(k.get("LeiosBlockCertified", 0) for k in kinds.values())
    if forged >= certificates:
        return {"verdict": "passed", "forged": forged, "problems": []}
    return {"verdict": "incomplete", "forged": forged,
            "problems": [f"the reference nodes forged {forged} certifying blocks, fewer than the {certificates} asked "
                         "for: the load or the time ran out first"]}


def forging_severities(kinds):
    """The follower's severities for a forging follower: a block of its own that its chain selection did not adopt
    (`didntAdoptBlock`, Error as the reference's `TraceDidntAdoptBlock`) is a lost slot battle in a cluster of
    several pools, not a failure of the node; `forging_verdict` judges its blocks by the reference nodes' chains."""
    return {**kinds, "didntAdoptBlock": "Warning"}


def forging_verdict(chains, closures, events, outcomes, voters=None, gap=None, epoch_length=None):
    """The verdict on a forging follower: its ranking blocks (`forged` lines, by hash), the endorser blocks it forged
    (`leiosBlockForged`, by slot and hash, as the same body may be forged again) and its certifying blocks, on the chain every reference node holds
    (`common_chain`). None forged of a kind is incomplete (CNF-2); forged and none on every node's chain fails. Each
    of its endorser blocks the chain announces is judged by every reference node's traces of it (`outcomes`,
    {node: eb_outcomes}; `eb_problems`), the vote by `voters`, the nodes with a BLS key, every node by default; the
    closure of each of them a certifying block of the chain certifies, as the child of its announcing block, must be
    in every reference node's LeiosDB (`closures`, {node: (slot, EB hash)}), which keeps no uncertified one's. None of them
    certified is incomplete where no reference node found one certifiable, or where no voter held a seat to vote
    for it (`NO_COMMITTEE_REASONS`), and fails where one was. Whether one was certifiable is the reference nodes'
    samples of the adaptive endorsements, or, given the certification `gap` in slots and the `epoch_length` for a build
    that traces none (`samples_adaptive_endorsements`), the chain's (`leios_traces.certifiable_by_chain`). Its votes
    are judged by `voting_verdict`."""
    voters = set(outcomes) if voters is None else set(voters)
    common = common_chain(chains)
    ours = {e["hash"]: e["slot"] for e in events if e.get("event") == "forged" and "hash" in e}
    ebs = {(e.get("slot"), e["hash"]) for e in events if e.get("event") == "leiosBlockForged" and "hash" in e}
    certified_at = {e["atSlot"] for e in events if e.get("event") == "leiosBlockCertified" and "atSlot" in e}
    on_chain = [b for b in common if b["hash"] in ours]
    dijkstra = [b for b in on_chain if b["era"] == "dijkstra"]
    # every announcement of the follower's ranking blocks on the chain, whatever its forge traces name
    announcing = [b for b in on_chain if b["announces"] is not None]
    # a certifying block certifies the endorser block its parent announces: the follower's announcing blocks with a
    # certifying child, each EB by the block that announced it, as the same body may be announced again
    parents = {b["prevHash"] for b in common if b["certifies"]}
    certified = {(b["slot"], b["announces"]) for b in announcing if b["hash"] in parents}
    everywhere = [point for point in sorted(certified) if all(point in closures.get(n, set()) for n in chains)]
    def seated(point):
        """Whether a voter could vote at `point`: one that voted, or gave a reason other than having no seat."""
        return any(o.get(point) is not None and (o[point]["votedFor"] or
                                                 any(r not in NO_COMMITTEE_REASONS for r in o[point]["notVoted"]))
                   for n, o in outcomes.items() if n in voters)
    # certifiable where a sample, or the chain, found the next block late enough, and a committee could vote
    by_chain = set() if gap is None else leios_traces.certifiable_by_chain(common, gap, epoch_length)
    certifiable = sorted({b["announces"] for b in announcing
                          if ((b["slot"], b["announces"]) in by_chain or
                              any(o.get((b["slot"], b["announces"]), {}).get("certifiable")
                                  for o in outcomes.values()))
                          and seated((b["slot"], b["announces"]))})
    certifying = [b for b in on_chain if b["certifies"]]
    first = min((b["slot"] for b in common if b["era"] == "dijkstra"), default=None)
    forged_dijkstra = [h for h, slot in ours.items() if first is not None and slot >= first]
    problems, incomplete = [], []
    for kind, made, held in (("Dijkstra ranking block", forged_dijkstra, dijkstra),
                             ("endorser block", ebs, announcing),
                             ("certifying block", certified_at, certifying)):
        if not made:
            incomplete.append(f"the follower forged no {kind}")
        elif not held:
            problems.append(f"none of the follower's {len(made)} {kind}s is on every reference node's chain")
    for b in announcing:
        if (b["slot"], b["announces"]) not in ebs:
            problems.append(f"the follower's block {b['blockNo']} announces endorser block {b['announces'][:16]} at "
                            f"slot {b['slot']}, which no endorser block it traced forging is")
        problems += eb_problems(b, outcomes, voters)
    for slot, eb in sorted(certified - set(everywhere)):
        missing = [n for n in sorted(chains) if (slot, eb) not in closures.get(n, set())]
        problems.append(f"the closure of the follower's certified endorser block {eb[:16]} of slot {slot} is not in "
                        f"the LeiosDB of reference nodes {missing}")
    if announcing and not certified:
        if certifiable:
            problems.append(f"none of the follower's {len(announcing)} endorser blocks on the chain is certified, "
                            f"though a reference node found {len(certifiable)} certifiable")
        else:
            incomplete.append(f"none of the follower's {len(announcing)} endorser blocks on the chain was "
                              "certifiable: each next block came inside the certification gap")
    verdict = "failed" if problems else "incomplete" if incomplete else "passed"
    return {"verdict": verdict, "problems": problems + incomplete, "forged": len(ours),
            "onChain": len(on_chain), "dijkstraOnChain": len(dijkstra), "endorserBlocksForged": len(ebs),
            "endorserBlocksOnChain": len(announcing), "endorserBlocksCertified": len(certified),
            "endorserBlocksCertifiable": len(certifiable), "endorserBlocksEverywhere": len(everywhere),
            "certifyingForged": len(certified_at),
            "certifyingOnChain": len(certifying), "lines": scarab_counts(events),
            "certifying": [{"blockNo": b["blockNo"], "slot": b["slot"], "hash": b["hash"],
                            "signers": b["signers"]} for b in certifying]}


def kind_counts(text, translating):
    """{kind: count} from the `uniq -c` lines of `KIND_COUNT_COMMAND` (`   3 "kind":"LeiosVoted"`): where
    `translating`, rc-2026w50's matches counted as the rc-2026w49 kind they are (`W50_KIND_COUNTED`); otherwise
    passed over, as an rc-2026w49 node traces some of them beside its own kinds."""
    counts = {}
    for line in text.splitlines():
        count, _, kind = line.strip().partition(" ")
        if not count.isdigit():
            continue
        if kind in W50_KIND_COUNTED:
            if not translating:
                continue
            counts[W50_KIND_COUNTED[kind]] = counts.get(W50_KIND_COUNTED[kind], 0) + int(count)
        elif kind.startswith('"kind":"'):
            counts[kind[len('"kind":"'):-1]] = counts.get(kind[len('"kind":"'):-1], 0) + int(count)
    return counts


def immutable_chain(name, node):
    """The described blocks of node `node`'s ImmutableDB, in order."""
    db = f"{ENV}/node-data/node{node}/db/immutable"
    blocks = []
    for chunk in in_ref(name, f"ls {db} | grep '\\.chunk$' | sort").stdout.split():
        data = subprocess.run(["docker", "exec", ref(name), "cat", f"{db}/{chunk}"],
                              capture_output=True, check=True).stdout
        blocks += [describe_leios_block(b) for b in split_chunk(data)]
    return blocks


def leios_closures(name, node, into):
    """The points, (slot, EB hash), whose closure node `node`'s LeiosDB holds, in its volatile or immutable partition.
    The files are copied into `into` with their write-ahead logs and read (`closures_in`)."""
    db = f"{ENV}/node-data/node{node}/db"
    target = into / f"node{node}"
    target.mkdir(parents=True, exist_ok=True)
    points = set()
    for part in ("leios.vol.db", "leios.imm.db"):
        for suffix in ("", "-wal", "-shm"):
            r = subprocess.run(["docker", "exec", ref(name), "cat", f"{db}/{part}{suffix}"], capture_output=True)
            if r.returncode == 0:
                (target / f"{part}{suffix}").write_bytes(r.stdout)
        if (target / part).exists():
            points |= closures_in(target / part)
    return points


def closures_in(partition):
    """{(slot, EB hash)} of the closures a partition of a LeiosDB holds, read with Python's sqlite3. It has one `ebs`
    table, a row per announced point, whose key is the slot and the hash, with a marker byte per transaction, set
    when that transaction is written (ouroboros-consensus ea09ca5b `Storage/LeiosDB/Impl/SQLite/Schema.hs:21-47`): the
    closure is held when every marker is set. The same endorser block announced at another slot has a row of its
    own."""
    with contextlib.closing(sqlite3.connect(partition)) as connection:
        rows = connection.execute("SELECT ebSlot, ebHashBytes, txWritten FROM ebs")
        return {(slot, bytes(h).hex()) for (slot, h, written) in rows if all(bytes(written))}


def node_pids(container):
    """The process ids of the nodes in `container`. An answer that is neither ids nor that there are none, such as
    docker's own error, is refused: it does not show that the nodes ended."""
    r = docker("exec", container, "/bin/sh", "-c",
               "p=$(pidof cardano-node); case $? in 0) echo $p;; 1) echo none;; esac", check=False, timeout=60)
    found = r.stdout.split()
    if r.returncode != 0 or not found:
        raise SystemExit(f"the nodes cannot be listed: {(r.stderr or '').strip()[:300]}")
    return set() if found == ["none"] else set(found)


def stop_nodes(container, wait=60, kill=False):
    """Interrupt every node of `container`, the id of the one the run started, by its process id and wait for them to
    exit, so their databases are closed. With `kill`, those of them still running after `wait` seconds are killed;
    returns whether any was. Raises when one runs on, or when docker does not say that none does."""
    def signalled(signal, pids, seconds):
        docker("exec", container, "/bin/sh", "-c", f"kill -{signal} {' '.join(sorted(pids))}", check=False, timeout=60)
        deadline = time.monotonic() + seconds
        while (left := pids & node_pids(container)) and time.monotonic() <= deadline:
            time.sleep(1)
        return left
    pids = node_pids(container)
    left = signalled("INT", pids, wait) if pids else pids
    killed = bool(left) and kill
    if killed:
        left = signalled("KILL", left, 10)
    if left:
        raise SystemExit(f"the nodes did not stop within {wait} s")
    return killed


# ---------------------------------------------------------------- the run

def _json(name, command, timeout=60):
    return json.loads(in_ref(name, command, timeout=timeout).stdout)


class OutOfTime(SystemExit):
    """A run whose time (`--timeout`) ended in a wait."""


class Waits:
    """The waits of a run for its reference cluster, node 1's tip asked for each, until the run's `deadline`."""

    def __init__(self, name, timeout, deadline):
        self.name, self.timeout, self.deadline, self.late = name, timeout, deadline, None

    def wait_for(self, what, done, poll=1.0):
        """`done` of node 1's tip once it is true; `OutOfTime` at the deadline, also for an answer that came after it."""
        while True:
            t = tip(self.name)
            result = done(t) if t is not None and "epoch" in t else None
            if time.monotonic() > self.deadline:
                raise OutOfTime(f"{what} did not happen within {self.timeout} s (tip {t})")
            if result:
                return result
            time.sleep(poll)

    def settle(self, what, done):
        """`wait_for`, after the load: at the deadline the run goes on to its judge with what there is, and `late`
        says what it did not wait out, so that it cannot pass (`refusal`)."""
        try:
            self.wait_for(what, done)
        except OutOfTime as end:
            self.late = self.late or str(end.code)

    def ended(self, started):
        """The run's time in seconds, taken once: when the last check of the running nodes has ended. Later than the
        deadline is `late`. What follows, the nodes' stop and the reading of what they left, does not count."""
        now = time.monotonic()
        if now > self.deadline:
            self.late = self.late or f"the last check ended after the {self.timeout} s of the run"
        return round(now - started)


def run_verdict(verdict, refused):
    """The run's verdict in `leios.json`: the chain's (`verdict`, `judge`), a pass only if nothing refused the run
    (`refusal`), whose reason it then names."""
    return {**verdict, "pass": refused is None, "chainPass": verdict["pass"], "refused": refused}


def refusal(verdict, follow, reference, late):
    """Why a judged run is no pass, or None: what the chain's judge and then the follower's found wrong, and else what
    makes it incomplete, the end of its time (`Waits.late`) among it."""
    judged = {"verdict": None} if follow is None else follow["verdict"]
    if not verdict["pass"]:
        return f"leios-traffic failed: {verdict['problems']}"
    if judged["verdict"] == "failed":
        return f"leios-traffic --follow failed: {judged['problems']}"
    if late is not None:
        return f"INCOMPLETE: leios-traffic: {late}"
    if reference["verdict"] == "incomplete":
        return f"INCOMPLETE: leios-traffic: {reference['problems']}"
    if judged["verdict"] == "incomplete":
        return f"INCOMPLETE: leios-traffic --follow: {judged['incomplete']}"
    return None


def write_unjudged(args, root, started, late):
    """`leios.json` of a run whose time ended before its load did, when there is no chain of the run to judge."""
    summary = {"image": getattr(args, "node_image", None) or LEIOS_IMAGE, "seconds": round(time.monotonic() - started),
               "verdict": {"pass": False, "problems": [late]}, "outOfTime": late}
    (root / "leios.json").write_text(json.dumps(summary, indent=2))
    print(json.dumps(summary), flush=True)


class NotStarted(SystemExit):
    """A run refused before anything of it exists (`require_start`), so there is nothing of it to judge."""


def require_start(args):
    """Refuse a run that could not start or end: its flags, a run directory already there, with a follower the
    classes it runs (`leios_follow.require_classes`), and its epochs."""
    if getattr(args, "follow_restart", False) and (not getattr(args, "follow", False)
                                                   or getattr(args, "follow_vote", None) is not None
                                                   or getattr(args, "follow_forge", None) is not None):
        raise SystemExit("--follow-restart needs --follow, without --follow-vote or --follow-forge")
    if getattr(args, "snapshot_restart", False) and (not getattr(args, "follow", False)
                                                     or getattr(args, "follow_restart", False)):
        raise SystemExit("--snapshot-restart needs --follow, without --follow-restart")
    root = data_root(args.name)
    if root.exists():
        raise SystemExit(f"{root} exists; run `devnet.py down` first")
    if getattr(args, "follow", False):
        leios_follow.require_classes(args)
    dijkstra_plan(args.dijkstra_epoch, args.genesis_protocol_major)


def leios_traffic(args):
    try:
        require_start(args)
    except SystemExit as refused:
        raise NotStarted(refused.code) from refused
    started = time.monotonic()
    root = data_root(args.name)
    if root.exists():
        raise NotStarted(f"{root} exists; run `devnet.py down` first")
    try:
        verify_reference_image()
    except SystemExit as refused:
        raise NotStarted(refused.code) from refused
    try:
        ref_launch = claim_run_dir(
            args.name, root, marker_file="ref.launch",
            exist_message=f"{root} exists; run `devnet.py down` first",
            subdirs=("genesis",),
        )
    except SystemExit as refused:
        raise NotStarted(refused.code) from refused
    # what the run started, by docker's id and by launch token: all it stops and removes
    args.launches = []
    args.reference = start_reference(args.name, cpus=args.cpus, memory=args.memory, work=args.work_size,
                                     launch_id=ref_launch, expect_launch=True,
                                     node_image=getattr(args, "node_image", None)).stdout.strip()
    try:
        _drive(args, root, started)
    except OutOfTime as end:
        write_unjudged(args, root, started, str(end.code))
        raise SystemExit(f"INCOMPLETE: leios-traffic: {end.code}") from end
    finally:
        # `--keep` leaves the reference container, with its nodes' databases in its tmpfs (its nodes stopped), and the follower's database in the run directory, for a later step such as a snapshot export or
        # import against them; `devnet.py --name <name> down` removes them
        if getattr(args, "follow", False):
            leios_follow.remove(args)  # it lives in the reference container's network namespace
        if getattr(args, "keep", False):
            _stop_kept(args.reference)
        else:
            _remove_reference(args.reference, root, args.pools)


def _stop_kept(container):
    """Stop the nodes of a reference container that `--keep` leaves, however the run ended: nothing to do after a run
    that was judged. Nodes that do not stop on the interrupt are killed, and the line printed says that their
    databases were not closed; so is a failure to stop them, as the run's own end is what it exits with."""
    try:
        if stop_nodes(container, kill=True):
            print(json.dumps({"nodesKilled": "the nodes did not stop on the interrupt"}), flush=True)
    except (SystemExit, OSError, subprocess.SubprocessError) as e:
        print(json.dumps({"nodesNotStopped": str(e)}), flush=True)


def _remove_reference(container, root, pools):
    """The reference container this run started, removed on every exit: its nodes, its tmpfs (databases and the
    run's throwaway keys) go with it. The nodes' logs are kept in the run directory first, for a failed run's
    diagnosis; `leios.json` is already there."""
    for n in range(1, pools + 1):
        log = subprocess.run(["docker", "exec", container, "cat", f"/work/node{n}.log"], capture_output=True)
        if log.returncode == 0:
            (root / f"node{n}.log").write_bytes(log.stdout)
    subprocess.run(["docker", "rm", "-f", container], capture_output=True)


def _drive(args, root, started):
    log = lambda m: print(json.dumps(m), flush=True)  # noqa: E731
    image_slot = read_json(args.name, f"{IMAGE_CONFIG}/shelley-genesis.json")["slotLength"]
    spec = dijkstra_spec(read_json(args.name, f"{IMAGE_CONFIG}/dijkstra-genesis.json"), image_slot, args.slot_length)
    gap = certification_gap(spec, args.slot_length)
    log({"leiosPeriodsMs": {k: spec[k] for k in LEIOS_PERIODS}, "certificationGapSlots": gap,
         "certifiableShare": round(certifiable_share(args.active_slots_coeff, gap), 3)})
    in_ref(args.name, f"mkdir -p {ENV}-spec {TX} {LOAD}")
    put_file(args.name, f"{ENV}-spec/dijkstra.json", json.dumps(spec, indent=2))
    make_network(args, spec_dijkstra=f"{ENV}-spec/dijkstra.json",
                 config_extra={"LeiosMinOfferLead": args.min_offer_lead,
                               **egress_poll_interval(args),
                               **announcement_age_limits(spec)},
                 lead=leios_follow.CLOCK_LEAD if getattr(args, "follow", False) else START_LEAD)
    for n in range(1, args.pools + 1):
        in_ref(args.name, bls_keygen_command(n))
    forging = getattr(args, "follow_forge", None)
    voting = forging if forging is not None else getattr(args, "follow_vote", None)
    quiet = set(getattr(args, "quiet_pool", None) or ())
    if quiet and (voting is None or voting in quiet or not quiet <= set(range(1, args.pools + 1))):
        raise SystemExit("--quiet-pool needs --follow-vote, pools 1..N other than the follower's")
    voter = None
    if forging is not None and (forging in (1, args.follow_node) or getattr(args, "follow_vote", None) is not None):
        # node 1 answers the scenario's queries, and the follower follows `--follow-node`: neither can be absent
        raise SystemExit(f"--follow-forge {forging} needs a pool other than 1 and --follow-node, and no --follow-vote")
    if voting is not None:
        if not getattr(args, "follow", False) or not 1 <= voting <= args.pools:
            raise SystemExit(f"--follow-vote/--follow-forge {voting} needs --follow and a pool 1..{args.pools}")
        # the pool's throwaway keys of this run, for the follower; its reference node runs without its BLS key
        keys = root / "voter"
        keys.mkdir(mode=0o700)
        for f in VOTER_FILES:
            raw = subprocess.run(["docker", "exec", ref(args.name), "cat", f"{ENV}/pools-keys/pool{voting}/{f}"],
                                 capture_output=True, check=True).stdout
            (keys / f).write_bytes(raw)
            (keys / f).chmod(0o600)
        voter = (f"127.0.0.1:{VOTER_PORT}", keys)
    ports = start_nodes(args, root,
                        bls_key=lambda n: None if n == voting or n in quiet else f"{ENV}/pools-keys/pool{n}/bls.skey",
                        extra_roots=lambda n: (VOTER_PORT,) if voting is not None else (), skip=forging)

    deadline = started + args.timeout
    following = getattr(args, "follow", False)
    severities = leios_follow.severities(leios_follow.EVENT_KINDS.read_text()) if following else {}
    if forging is not None:
        severities = forging_severities(severities)
    follower, follower_failure = None, None
    restarting = following and getattr(args, "follow_restart", False)
    reopening = following and getattr(args, "snapshot_restart", False)
    restart = None

    def restart_pending():
        """Whether a restart asked for is still to come, or the forger has not forged since it."""
        if not (restarting or reopening):
            return False
        return restart is None or (reopening and forging is not None and
                                   not forged_since(read_log(SINGLE_FOLLOWER.log(root))[0], restart))

    net = f"--testnet-magic {MAGIC} --socket-path {socket()}"

    waits = Waits(args.name, args.timeout, deadline)
    wait_for = waits.wait_for

    if following:
        # in the lead of the network's clock, so that it has the chain's first blocks
        follower = leios_follow.start(args, voter, forges=forging is not None)
        log({"followerStarted": {"node": args.follow_node, "port": ports[args.follow_node]}})
        late = leios_follow.late_start(root, follower, severities, deadline) if forging is not None else None
        if late:
            raise OutOfTime(late)
    entered = wait_for("Dijkstra", lambda t: t if t.get("era", "").lower() == "dijkstra" else None)
    log({"dijkstra": entered})
    pparams = _json(args.name, f"{CLI} query protocol-parameters {net}")
    capacity = rb_capacity(pparams)
    # the pools whose BLS keys are registered: the genesis pools and, with --undelegated-pool, one more
    registered = args.pools + (1 if getattr(args, "undelegated_pool", False) else 0)
    if registered > args.pools:
        in_ref(args.name, undelegated_pool_keys_command(registered))
    for n in range(1, registered + 1):
        in_ref(args.name, registration_certificate_command(n, pparams["minPoolCost"], spec["minPoolMargin"]))
    address = in_ref(args.name, f"{CLI} address build --payment-verification-key-file "
                                f"{ENV}/utxo-keys/utxo1/utxo.vkey --testnet-magic {MAGIC}").stdout.strip()
    utxo = _json(args.name, f"{CLI} query utxo --address {address} {net} --output-json")
    txin = max(utxo, key=lambda i: utxo[i]["value"]["lovelace"])
    r = in_ref(args.name, registration_tx_command(registered, txin, address), check=False, timeout=120)
    if r.returncode != 0:
        raise SystemExit(f"the BLS registrations were refused: {(r.stderr or r.stdout).strip()[:800]}")
    register_txid = r.stdout.strip().splitlines()[-1]
    included = wait_for("the BLS registrations' inclusion", lambda t: t if tx_spent(args.name, address, txin) else None)
    _, revision = running_reference(args.name)
    seated = included["epoch"] + committee_delay(revision)
    translating = leios_traces.translates(revision)
    pools_state = in_ref(args.name, f"{CLI} query pool-state --all-stake-pools {net} --output-json", check=False)
    log({"registered": register_txid, "includedByEpoch": included["epoch"], "committeeEpoch": seated,
         "poolState": (pools_state.stdout or pools_state.stderr).strip()[:3000]})

    # the load: chained fan-outs from the registration's change, then one padded transaction per fan-out output
    fee = pparams["txFeePerByte"] * pparams["maxTxSize"] + pparams["txFeeFixed"]
    utxo = _json(args.name, f"{CLI} query utxo --address {address} {net} --output-json")
    txin, value = f"{register_txid}#0", utxo[f"{register_txid}#0"]["value"]["lovelace"]
    fans, inputs = [], []
    for k, outputs in enumerate(fan_out_plan(args.load_txs, FAN_OUT_PER_TX)):
        command, value = fan_out_command(k, txin, value, address, outputs, fee)
        fan_txid = in_ref(args.name, command).stdout.strip().splitlines()[-1]
        fans.append(f"{TX}/fan{k}.tx")
        inputs += [f"{fan_txid}#{i}" for i in range(outputs)]
        txin = f"{fan_txid}#{outputs}"
    ok, failed = submission_outcomes(fans, in_ref(args.name, submit_all_script(fans, parallelism=1, cli=CLI), timeout=120,
                                        check=False))
    if failed:
        raise SystemExit(f"the fan-out transactions were refused: {failed}")
    put_file(args.name, f"{LOAD}/meta.json", json.dumps(padding_metadata(args.load_tx_bytes)))
    put_file(args.name, f"{LOAD}/inputs", "".join(f"{i} {txin_i}\n" for i, txin_i in enumerate(inputs)))
    in_ref(args.name, load_txs_script(address, fee), timeout=60 + args.load_txs)
    wait_for("the fan-outs' inclusion", lambda t: t if txin in _json(
        args.name, f"{CLI} query utxo --address {address} {net} --output-json") else None)
    tx_bytes = len(bytes.fromhex(json.loads(in_ref(args.name, f"cat {LOAD}/t0.tx").stdout)["cborHex"]))
    if tx_bytes > pparams["maxTxSize"]:
        raise SystemExit(f"a load transaction of {tx_bytes} bytes exceeds maxTxSize {pparams['maxTxSize']}")
    target = math.ceil(capacity * args.overflow)
    log({"loadTxs": args.load_txs, "loadTxBytes": tx_bytes, "rbCapacityBytes": capacity, "mempoolTargetBytes": target})

    wait_for("the committee's epoch", lambda t: t if t["epoch"] >= seated else None)
    committee = in_ref(args.name, f"{CLI} query leios-committee {net}", check=False)
    log({"committeeSeated": seated, "leiosCommittee": (committee.stdout or committee.stderr).strip()[:2000]})

    # The load runs until the nodes' logs show what the run is for (`load_end`); reading the chains is too slow to do
    # between waves (a full ImmutableDB of padded blocks takes seconds per node in Python). The judge reads them
    # once the certifying block is `k + 2` blocks deep on every node and the nodes have stopped.
    left = list(range(args.load_txs))
    submitted, rejected, last_check, counts = 0, 0, time.monotonic(), {}
    # LocalTxMonitor on both nodes, before the load fills the reference's mempool: the first load transaction
    monitored = None
    if following and left:
        first = left.pop(0)
        tx = bytes.fromhex(json.loads(in_ref(args.name, f"cat {LOAD}/t{first}.tx").stdout)["cborHex"])
        monitored = leios_follow.monitor_comparison(args.name, tx, root)
        if leios_follow.delivered(monitored):
            submitted += 1
        else:  # the reference does not hold it: the load submits it as any other
            left.insert(0, first)
        log({"txMonitor": leios_follow.monitor_verdict(monitored)})
    # what the load did since the last look at the logs: passes, waves, the mempool sizes it saw
    window = {"passes": 0, "waves": 0, "mempoolMin": None, "mempoolMax": 0}
    shown, limit = False, load_limit(args, time.monotonic(), deadline)
    while (ended := load_end(shown, time.monotonic() >= limit, bool(left), restart_pending)) is None:
        size = _json(args.name, f"{CLI} query tx-mempool info {net}")["sizeInBytes"]
        window.update(passes=window["passes"] + 1, mempoolMax=max(window["mempoolMax"], size),
                      mempoolMin=size if window["mempoolMin"] is None else min(window["mempoolMin"], size))
        wave = wave_size(size, target, tx_bytes, len(left))
        if wave:
            files = [f"{LOAD}/t{i}.tx" for i in left[:wave]]
            left = left[wave:]
            ok, failed = submission_outcomes(files, in_ref(args.name, submit_all_script(files, cli=CLI), timeout=120,
                                                 check=False))
            window["waves"] += 1
            submitted, rejected = submitted + len(ok), rejected + len(failed)
            for f, error in failed.items():
                log({"rejected": f, "error": error})
        if restarting and restart is None and follower_failure is None:
            follower, restart, follower_failure = _restart_follower(args, root, follower, severities, log, translating)
            if follower_failure:
                log({"followerFailed": follower_failure})
                break
        if reopening and restart is None and follower_failure is None:
            follower, restart, follower_failure = _reopen_follower(args, root, follower, severities, log, voter,
                                                                   forging is not None, translating)
            if follower_failure:
                log({"followerFailed": follower_failure})
                break
        if time.monotonic() - last_check > args.check_seconds:
            counts = kind_counts(in_ref(args.name, KIND_COUNT_COMMAND, check=False).stdout, translating)
            log({"submitted": submitted, "left": len(left), **window, "traces": counts})
            window = {"passes": 0, "waves": 0, "mempoolMin": None, "mempoolMax": 0}
            last_check = time.monotonic()
            if following:
                follower_failure = leios_follow.problem(root, follower, severities)
                if follower_failure:
                    log({"followerFailed": follower_failure})
                    break
            if forging is not None:
                forge_log = leios_follow.final_log(root)[0]
                counts["scarab"] = scarab_counts(forge_log)
                log({"scarab": counts["scarab"]})
            shown = counts.get("LeiosBlockCertified", 0) >= args.certificates and (
                forging is None or forged_enough(args, forge_log, lambda: certifying_forges(
                    in_ref(args.name, CERTIFIED_COMMAND, check=False).stdout.splitlines(), translating)))
        time.sleep(0.5)
    deep = max(t["block"] for t in (tip(args.name, n) for n in ports) if t) + args.security_param + 2
    log({"loadStopped": submitted, "why": ended or "the follower failed",
         "certifyingBlocksForged": counts.get("LeiosBlockCertified", 0), "untilBlock": deep})
    for n in ports:
        def reached(_, n=n):
            t = tip(args.name, n)
            return t if t is not None and t.get("block", 0) >= deep else None
        waits.settle(f"node {n}'s block {deep}", reached)

    follow = None
    if following:
        follow = _follow_end(args, root, follower, severities, deep, follower_failure, log, deadline)
        last = follow["lastBlock"] if follow["lastBlock"] is not None else 0
        past = last + args.security_param + 2
        for n in ports:
            def beyond(_, n=n):
                t = tip(args.name, n)
                return t if t is not None and t.get("block", 0) >= past else None
            waits.settle(f"node {n}'s block {past}", beyond)
    seconds = waits.ended(started)
    stop_nodes(args.reference)
    chains = {n: immutable_chain(args.name, n) for n in ports}
    with tempfile.TemporaryDirectory(dir=root) as scratch:
        closures = {n: leios_closures(args.name, n, pathlib.Path(scratch)) for n in ports}
    kinds, reasons, outcomes, refused, certified, counts = {}, {}, {}, {}, set(), {}
    for n in ports:
        lines = subprocess.run(["docker", "exec", ref(args.name), "cat", f"/work/node{n}.log"],
                               capture_output=True, text=True, check=True).stdout.splitlines()
        kinds[n], reasons[n] = trace_kinds(lines, translating)
        outcomes[n] = eb_outcomes(lines, translating)
        refused[n] = leios_follow.refused_requests(lines, ports.values(), translating)
        certified |= leios_follow.certified_points(lines, translating)
        counts |= leios_follow.forged_counts(lines, translating)
    verdict = judge(chains, closures, kinds, certificates=args.certificates)
    # the certifying blocks the reference nodes forged, apart from the follower's: those on the chain may be all
    # a forging follower's
    reference = reference_certifying(kinds, args.certificates)
    if following:
        common = common_chain(chains)
        events, other = leios_follow.final_log(root)
        scala, unrecognised = leios_follow.follower_chain(events)
        tip_no = scala[-1]["blockNo"] if scala else -1
        points = sorted({(b["slot"], b["announces"]) for b in common if b["announces"] and b["blockNo"] <= tip_no})
        kept = set() if restart is None else set(restart.get("stored", ()))
        store, store_problems = leios_follow.store_check(args, root, sorted({*points, *kept}))
        judged = leios_follow.judge_follower(common, scala, store, events, other, severities, args.security_param,
                                             whole=follow["ledgerState"], queries=follow["versionQueries"],
                                             exit_code=follow["exit"],
                                             unrecognised=unrecognised, monitor=monitored,
                                             removed_upto=(immutable_tip(events[restart["from"]:])
                                                           if restarting and restart is not None else None))
        judged["problems"] = ([follow["failure"]] if follow["failure"] else []) + store_problems + judged["problems"]
        own_certified, own_counts = leios_follow.forged_by_follower(events)
        refusals = leios_follow.refused_verdict(refused, events, common, certified | own_certified,
                                                counts | own_counts, one_peer=voting is None)
        judged["problems"] = judged["problems"] + refusals["problems"]
        judged["incomplete"] = judged["incomplete"] + refusals["incomplete"]
        if refusals["incomplete"] and judged["verdict"] == "passed":
            judged["verdict"] = "incomplete"
        follow["refusedRequests"] = refusals
        submission = leios_follow.submission_verdict(follow["refusedSubmission"])
        judged["problems"] = judged["problems"] + submission["problems"]
        judged["incomplete"] = judged["incomplete"] + submission["incomplete"]
        if submission["incomplete"] and judged["verdict"] == "passed":
            judged["verdict"] = "incomplete"
        if restarting:
            restarted = (restart_verdict(events[restart["from"]:], store, restart, common) if restart is not None
                         else {"verdict": "failed", "problems": ["the follower was not restarted"]})
            follow["restart"] = {"tip": (restart or {}).get("logged", [{}])[-1],
                                 "targets": (restart or {}).get("targets"), **restarted}
            judged["problems"] = judged["problems"] + restarted["problems"]
        if reopening:
            reopened = (snapshot_restart_verdict(events[restart["from"]:], common, restart, store,
                                                 args.dijkstra_epoch * args.epoch_length, forging is not None)
                        if restart is not None
                        else {"verdict": "failed", "problems": ["the follower was not restarted"], "incomplete": []})
            follow["snapshotRestart"] = reopened
            judged["problems"] = judged["problems"] + reopened["problems"]
            judged["incomplete"] = judged["incomplete"] + reopened["incomplete"]
            if reopened["incomplete"] and judged["verdict"] == "passed":
                judged["verdict"] = "incomplete"
        if judged["problems"]:
            judged["verdict"] = "failed"
        follow = {**follow, "verdict": judged, "storeChecked": len(points)}
        if voting is not None:
            cast = follower_votes(events)
            acquired = {}
            for n in ports:
                lines = subprocess.run(["docker", "exec", ref(args.name), "cat", f"/work/node{n}.log"],
                                       capture_output=True, text=True, check=True).stdout.splitlines()
                acquired[n] = acquired_votes(lines, cast, translating)
            seats = sorted({v for _, v in cast})
            certificates = sum(1 for b in common if b.get("certifies"))
            with_seat = certified_with(common, seats)
            voted = voting_verdict(cast, acquired, certificates, with_seat, needed=bool(quiet))
            follow["voting"] = {"pool": voting, "quietPools": sorted(quiet), "cast": len(cast), "seats": seats,
                                "acquiredByNode": acquired, "certificatesWithSeat": with_seat,
                                "certificates": certificates, **voted}
            if forging is not None:
                forged = forging_verdict(chains, closures, events, outcomes, sorted(set(ports) - quiet),
                                         None if samples_adaptive_endorsements(revision) else gap,
                                         args.epoch_length)
                follow["forging"] = {"pool": forging, **forged}
                if forged["verdict"] == "failed":
                    voted = {"verdict": "failed", "problems": voted["problems"] + forged["problems"]}
                elif forged["verdict"] == "incomplete" and voted["verdict"] != "failed":
                    voted = {"verdict": "incomplete", "problems": voted["problems"] + forged["problems"]}
            if voted["verdict"] == "failed":
                judged["problems"] = judged["problems"] + voted["problems"]
                judged["verdict"] = "failed"
            elif voted["verdict"] == "incomplete" and judged["verdict"] == "passed":
                judged["incomplete"] = judged["incomplete"] + voted["problems"]
                judged["verdict"] = "incomplete"
    refused = refusal(verdict, follow, reference, waits.late)
    summary = {"referenceOnly": follow is None, "image": getattr(args, "node_image", None) or LEIOS_IMAGE,
               "nodeRevision": revision, "seconds": seconds,
               "verdict": run_verdict(verdict, refused), "outOfTime": waits.late, "referenceCertifying": reference, "follower": follow, "traces": kinds,
               "notVotedReasons": reasons,
               "loadSubmitted": submitted, "loadRejected": rejected,
               "ebClosuresPerNode": {n: len(c) for n, c in closures.items()},
               "cluster": {"pools": args.pools, "epochLength": args.epoch_length, "slotLength": args.slot_length,
                           "activeSlotsCoeff": args.active_slots_coeff, "securityParam": args.security_param,
                           "dijkstraEpoch": args.dijkstra_epoch, "committeeEpoch": seated,
                           "leiosPeriodsMs": {k: spec[k] for k in LEIOS_PERIODS}, "certificationGapSlots": gap,
                           "leiosMinOfferLead": args.min_offer_lead, "rbCapacityBytes": capacity,
                           "loadTxBytes": tx_bytes, "mempoolTargetBytes": target}}
    (root / "leios.json").write_text(json.dumps(summary, indent=2))
    print(json.dumps(summary), flush=True)
    if refused is not None:
        raise SystemExit(refused)


def _reference_block(name, timeout):
    """Node 1's tip as a block number, or None when it does not answer within `timeout` seconds."""
    try:
        return (tip(name, timeout=timeout) or {}).get("block")
    except subprocess.TimeoutExpired:
        return None


def _stop_for_restart(args, follower):
    """Stop the follower to start it again: (its exit status, why it did not stop cleanly or None)."""
    status = leios_follow.stop(args, follower)
    gone = not leios_follow.containers(args)
    if status not in (0, 143) or not gone:
        return status, f"the follower did not stop cleanly for its restart (exit {status}, container gone: {gone})"
    return status, None


def _reopen_follower(args, root, follower, severities, log, voter, forges, translating):
    """`--snapshot-restart`: the follower is stopped and started again on its whole database, with the pool's keys it
    had (`voter`, `forges`). It is stopped once it has logged the closure of an endorser block its chain certifies
    (`certified_and_held`), and a forging one also once its chain has kept Leios blocks of its own
    (`kept_leios_blocks`), so that its later blocks follow them. Before the start, its stopped store is asked for those
    endorser blocks: one it does not hold fails the run. Returns (follower, restart, failure), as `_restart_follower`
    does."""
    failure = leios_follow.problem(root, follower, severities)
    if failure:
        return follower, None, failure

    def held(chain, events):
        """The endorser blocks, or None if the reference nodes' logs could not be read."""
        read = in_ref(args.name, CERTIFIED_COMMAND, check=False)
        if read.returncode != 0:
            return None
        return certified_and_held(chain, events, certifying_forges(read.stdout.splitlines(), translating))
    events = leios_follow.final_log(root)[0]
    # the live tip may still lose its height, so it does not decide when to stop
    if (forges and not kept_leios_blocks(events)) or not held(leios_follow.selected_chain(events)[:-1], events):
        return follower, None, None
    status, unclean = _stop_for_restart(args, follower)
    if unclean:
        return follower, None, unclean
    events = read_log(SINGLE_FOLLOWER.log(root))[0]
    logged = leios_follow.selected_chain(events)
    points = held(logged, events)
    if points is None:
        return follower, None, "the reference nodes' logs could not be read once the follower had stopped"
    store, problems = leios_follow.store_check(args, root, points)
    closures = {point: tuple((store.get(point) or {}).get(k) for k in ("closureTxs", "closureDigest"))
                for point in points}
    lacking = [point for point, closure in closures.items() if None in closure]
    log({"followerSnapshotRestart": {"tip": logged[-1] if logged else None, "stopped": status,
                                     "certifiedEndorserBlocks": len(points), "lacking": lacking}})
    if problems or lacking or not points:
        return follower, None, (f"the stopped follower's store does not hold the endorser blocks it logged, "
                                f"{points}: lacking {lacking}, {problems}")
    return (leios_follow.start(args, voter, forges=forges),
            {"from": len(events), "logged": logged,
             "stored": closures}, None)


def _restart_follower(args, root, follower, severities, log, translating):
    """`--follow-restart`: once a certifying block a reference node forged is on the follower's chain within `k`
    blocks of its tip (`restart_target`), the follower is stopped, and only once it has stopped its endorser-block
    store is removed and the follower started again on its database, so that the start resumes a chain whose
    certifying block's closure it does not hold, as a node does whose host stopped before it fetched an endorser block
    (#1566). The targets are read again from the stopped follower's closed log. Returns (follower, restart, failure):
    before such a block, the follower as it is and no restart; after, the new follower and what `restart_verdict`
    reads."""
    failure = leios_follow.problem(root, follower, severities)
    if failure:
        return follower, None, failure
    certified = certified_blocks(in_ref(args.name, CERTIFIED_COMMAND, check=False).stdout.splitlines(), translating)
    if not restart_target(leios_follow.selected_chain(read_log(SINGLE_FOLLOWER.log(root))[0]), certified,
                          args.security_param):
        return follower, None, None
    status, unclean = _stop_for_restart(args, follower)
    if unclean:
        return follower, None, unclean
    events = read_log(SINGLE_FOLLOWER.log(root))[0]
    logged = leios_follow.selected_chain(events)
    # the traces again, so a certifying block forged while the follower stopped is a target too
    certified = certified_blocks(in_ref(args.name, CERTIFIED_COMMAND, check=False).stdout.splitlines(), translating)
    targets = restart_target(logged, certified, args.security_param + 1)
    if not targets:
        return follower, None, "the follower's certifying block left its last k blocks before it stopped"
    shutil.rmtree(SINGLE_FOLLOWER.directory(root, "db") / "leios")
    log({"followerRestart": {"tip": logged[-1], "targets": targets, "stopped": status}})
    return leios_follow.start(args), {"from": len(events), "logged": logged, "targets": targets,
                                      "immutable_slot": immutable_slot(events)}, None


# The fee of the transaction both nodes must refuse at the follower's end (#1597): far below any minimum fee, so the
# refusal is UTXO's `FeeTooSmallUTxO`, the outputs balancing the input
REFUSED_FEE = 1000


def refused_transaction(name):
    """A Dijkstra transaction the nodes must refuse, built offline and signed: utxo1's largest unspent output back to
    its address, less a fee of `REFUSED_FEE`; its bytes, or None with the reason it could not be built."""
    net = f"--testnet-magic {MAGIC} --socket-path {socket()}"
    try:
        address = in_ref(name, f"{CLI} address build --payment-verification-key-file "
                               f"{ENV}/utxo-keys/utxo1/utxo.vkey --testnet-magic {MAGIC}").stdout.strip()
        utxo = _json(name, f"{CLI} query utxo --address {address} {net} --output-json")
        txin = max(utxo, key=lambda i: utxo[i]["value"]["lovelace"])
        value = utxo[txin]["value"]["lovelace"]
        signed = _json(name, f"mkdir -p {TX} && {CLI} transaction build-raw --tx-in {txin} "
                             f"--tx-out {address}+{value - REFUSED_FEE} --fee {REFUSED_FEE} "
                             f"--out-file {TX}/refused.body && {CLI} transaction sign --tx-body-file {TX}/refused.body "
                             f"--signing-key-file {ENV}/utxo-keys/utxo1/utxo.skey --testnet-magic {MAGIC} "
                             f"--out-file {TX}/refused.tx && cat {TX}/refused.tx")
        return bytes.fromhex(signed["cborHex"]), None
    except (subprocess.SubprocessError, ValueError, KeyError) as e:
        return None, repr(e)[:400]


def _follow_end(args, root, follower, severities, deep, failure, log, deadline):
    """The follower's end (`leios_follow`): its catch-up to block `deep` and then to the reference's tip, unless it
    failed already; the same-point ledger state while both run; its stop. The wait at the tip ends with the run's own time limit, `deadline`.
    Never raises, so the judge always runs."""
    started = time.monotonic()
    if failure is None:
        failure = leios_follow.catch_up(root, follower, severities, deep, args.follow_catch_up, log)
    if failure is None:
        left = max(0.0, deadline - time.monotonic())
        failure = leios_follow.near_tip(root, follower, severities, lambda timeout: _reference_block(args.name, timeout),
                                        min(args.follow_catch_up, left), log)
    caught_up = round(time.monotonic() - started)
    whole = leios_follow.ledger_state(args) if failure is None else None
    log({"followerLedgerState": leios_follow.whole_verdict(whole)})
    queries = leios_follow.version_queries(args.name, root) if failure is None else None
    log({"followerVersionQueries": leios_follow.queries_verdict(queries)})
    refusal = None
    if failure is None:
        tx, why = refused_transaction(args.name)
        refusal = (leios_follow.refused_submission(args.name, root, tx, REFUSED_FEE) if tx is not None
                   else {"error": why, "kind": "build"})
        log({"followerRefusal": refusal})
    status = leios_follow.stop(args, follower)
    events, _ = leios_follow.final_log(root)
    last = leios_follow.tip_block(events)
    log({"followerStopped": status, "lastBlock": last, "failure": failure})
    return {"node": args.follow_node, "target": deep, "lastBlock": last, "failure": failure,
            "catchUpSeconds": caught_up, "ledgerState": whole, "refusedSubmission": refusal,
            "versionQueries": queries, "exit": status}
