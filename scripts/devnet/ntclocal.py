# SPDX-License-Identifier: Apache-2.0
"""LocalTxMonitor and local ChainSync clients (stdlib only) for the `ntc` scenario, and the
comparisons of the two nodes' answers over them.

Both protocols are spoken directly (mini-protocols 9 and 5), on top of the connection handling of
`ntcquery.LocalStateQuery`, so the raw CBOR of each answer can be compared byte for byte:

  * LocalTxMonitor: one acquired snapshot is walked on both nodes (sizes, measures, every
    transaction, membership of each held id under its own era's tag and Babbage's, of the first under
    a Byron id and chunked under Dijkstra's tag, and of an absent one, the measures again after the
    transactions were handed out). The two snapshots are comparable when they have the same slot and
    the same transactions in the same order; then every answer must be equal. Apart from the walk,
    each transaction id an era's decoder refuses, and each prefix of one it fails on before the id
    ends, must end the connection on both nodes, and the unusual ids both decoders take must get
    equal answers (`has_tx_ids`).
  * local ChainSync: both nodes are followed from one point; the whole blocks they send (the raw
    `#6.24(bytes)` item) must be equal for every block both sent.
"""
import hashlib
import threading
import time

from . import cborspan, ntcquery
from .cbor import Tag, enc, head
from .eracases import Held
from .ntcquery import decode
from .util import REPO

MONITOR, CHAIN_SYNC = 9, 5
DIJKSTRA = 7  # its index among the eras


def blake(data):
    return hashlib.blake2b(data, digest_size=32).digest()


class Session(ntcquery.LocalStateQuery):
    """One node-to-client connection with the LocalTxMonitor and ChainSync messages."""

    def request(self, protocol, message):
        """Send one message; the decoded reply and its raw bytes."""
        self._send(protocol, enc(message))
        reply = self._recv(protocol)
        return reply, self.last_raw

    # ---- LocalTxMonitor
    def acquire_snapshot(self):
        reply, _ = self.request(MONITOR, [1])
        assert reply[0] == 2, reply
        return reply[1]

    def await_snapshot(self):
        """AwaitAcquire: waits for the node's mempool to differ from the acquired snapshot."""
        reply, _ = self.request(MONITOR, [1])
        assert reply[0] == 2, reply
        return reply[1]

    def release_snapshot(self):
        self._send(MONITOR, enc([3]))

    def next_tx(self):
        """The raw reply `[6]` or `[6, tx]`."""
        return self.request(MONITOR, [5])[1]

    def has_tx(self, txid, era=6):
        return self.request(MONITOR, [7, [era, txid]])[1]

    def send_has_item(self, item):
        """Send `HasTx` of an id item given as raw CBOR, as written, without reading the reply."""
        self._send(MONITOR, b"\x82\x07" + item)

    def has_reply(self):
        """The raw reply to the `HasTx` sent last."""
        self._recv(MONITOR)
        return self.last_raw

    def has_item(self, item):
        """`HasTx` of an id item given as raw CBOR, sent as written."""
        self.send_has_item(item)
        return self.has_reply()

    def sizes(self):
        return self.request(MONITOR, [9])[1]

    def measures(self):
        return self.request(MONITOR, [11])[1]

    # ---- local ChainSync
    def find_intersect(self, points):
        """Points as (slot, hash) pairs, or None for Origin. The decoded reply."""
        wire = [[] if p is None else [p[0], p[1]] for p in points]
        return self.request(CHAIN_SYNC, [4, wire])[0]

    def request_next(self, timeout=180):
        """The next instruction as (decoded message, raw message); an AwaitReply is followed by
        the reply that ends the wait."""
        self._send(CHAIN_SYNC, enc([0]))
        reply = self._recv(CHAIN_SYNC)
        raw = self.last_raw
        if reply[0] == 1:
            reply = self._recv(CHAIN_SYNC)
            raw = self.last_raw
        return reply, raw


def raw_tx_id(tx):
    """The id of a transaction `[body, witnesses, is_valid, aux]`: the hash of the body's original bytes."""
    _, end = decode(tx, 1)  # skip the array head; the body is the first element
    return blake(tx[1:end])


def has_redeemers(tx):
    """Whether a transaction `[body, witnesses, is_valid, aux]` (its bytes) runs scripts: its witness set holds
    redeemers (key 5)."""
    witnesses = cborspan.children(tx, 0)[1]
    return any(decode(tx, key[0])[0] == 5 for key in cborspan.children(tx, witnesses[0])[0::2])


def tx_id(item):
    """The transaction id of a `[6, #6.24(tx)]` item."""
    value, _ = decode(item, 0)
    return raw_tx_id(value[1].value)


# the era a block's tag names (`encodeDisk` of `CardanoBlock`): Byron's epoch boundary blocks have a tag of their own
BLOCK_ERAS = ("byron", "byron", "shelley", "allegra", "mary", "alonzo", "babbage", "conway", "dijkstra")


def block_era(item):
    """The era of a block item `#6.24(bytes)` of `[tag, [header, ...]]`."""
    value, _ = decode(item, 0)
    return BLOCK_ERAS[decode(value.value, 1)[0]]


def block_point(item):
    """(slot, header hash) of a block item `#6.24(bytes)` of `[era, [header, ...]]`. A Byron header's hash is that of
    `[tag, header]`; it writes its slot within its epoch, which is not read here (None)."""
    value, _ = decode(item, 0)
    inner = value.value
    header, end = decode(inner, 3)
    if block_era(item) == "byron":
        return None, blake(inner[:2] + inner[3:end])
    return header[0][1], blake(inner[3:end])


def block_item(raw):
    """The block item of a raw `[2, block, tip]` message."""
    _, end = decode(raw, 2)
    return raw[2:end]


def block_number(item):
    """The block number of a block item `#6.24(bytes)` of `[era, [header, ...]]` (the header body's first field)."""
    value, _ = decode(item, 0)
    header, _ = decode(value.value, 3)
    return header[0][0]


def block_transactions(item):
    """The transactions of a Shelley-based block item `#6.24(bytes)` of `[era, [header, bodies, witness sets,
    auxiliary data, invalid indices]]`, in order, as (id hex, valid, plutus): the id is the hash of the body's
    original bytes, `valid` is false for an index the block lists as invalid (the flag a block carries for
    its transactions), and `plutus` is true when the witness set holds redeemers (key 5)."""
    value, _ = decode(item, 0)
    inner = value.value
    block = cborspan.children(inner, cborspan.children(inner, 0)[1][0])
    bodies = cborspan.children(inner, block[1][0])
    witnesses = cborspan.children(inner, block[2][0])
    invalid = set(decode(inner, block[4][0])[0]) if len(block) > 4 else set()
    return [(blake(inner[start:end]).hex(), index not in invalid,
             any(decode(inner, key[0])[0] == 5 for key in cborspan.children(inner, witness[0])[0::2]))
            for index, ((start, end), witness) in enumerate(zip(bodies, witnesses))]


def chain_from_origin(session):
    """Every block of the chain of an open `Session`, from Origin to the tip the node reports when it sends
    the last one, as (slot, header hash, block item), rollbacks applied. A rollback to a point that was not
    received is refused (RuntimeError): what came before it is not known."""
    if session.find_intersect([None])[0] != 5:
        raise RuntimeError("no intersection at Origin")
    blocks = []
    while True:
        reply, raw = session.request_next()
        if reply[0] == 3:
            to = reply[1]
            kept = 0 if not to else next((i + 1 for i, b in enumerate(blocks) if b[1] == to[1]), None)
            if kept is None:
                raise RuntimeError(f"rollback to a point that was not received: {to}")
            blocks = blocks[:kept]
            continue
        item = block_item(raw)
        slot, ident = block_point(item)
        blocks.append((slot, ident, item))
        if ident == reply[2][0][1]:
            return blocks


def transactions_held(session):
    """{transaction id: `Held`} of the chain of an open `Session`, each with the block that holds it. A transaction its
    block lists as invalid has none of its effects and is left out, and so are Byron's, which no case sends."""
    return {txid: Held(block_era(item), slot, ident.hex()) for slot, ident, item in chain_from_origin(session)
            if slot is not None for txid, valid, _ in block_transactions(item) if valid}


# ------------------------------------------------------------------ LocalTxMonitor comparison


def snapshot_transcript(session, reads_chunked=True):
    """Acquire a snapshot and walk it: the slot, then the raw answers of a fixed sequence of
    requests, a chunked id among them only if the reference `reads_chunked` ones. `txs` are the raw next-tx replies (the transactions, in order)."""
    slot = session.acquire_snapshot()
    out = {"slot": slot, "steps": []}

    def step(label, raw):
        out["steps"].append((label, raw))
        return raw

    step("sizes", session.sizes())
    step("measures", session.measures())
    step("has-absent", session.has_tx(bytes(32)))
    step("has-other-era", session.has_tx(bytes(32), era=5))
    txs = []
    while True:
        raw = session.next_tx()
        step(f"next-tx {len(txs)}", raw)
        if raw == b"\x81\x06":
            break
        txs.append(raw)
        if len(txs) == 1:
            step("measures after one next-tx", session.measures())
    out["txs"] = txs
    ids = [tx_id(raw[2:]) for raw in txs]
    out["ids"] = ids
    for i, ident in enumerate(ids):
        step(f"has {i}", session.has_tx(ident))
        # the reference compares ids by their hash, whatever the era (#924)
        step(f"has {i} in Babbage", session.has_tx(ident, era=5))
    if ids:
        step("has 0 as a Byron transaction id", session.request(MONITOR, [7, [0, [0, ids[0]]]])[1])
        if reads_chunked:
            step("has 0 chunked in Dijkstra", session.has_item(b"\x82\x07" + chunked(ids[0])))
    step("sizes after the walk", session.sizes())
    step("measures after the walk", session.measures())
    session.release_snapshot()
    return out


def chunked(data):
    """`data` as an indefinite (chunked) byte string of two chunks."""
    half = len(data) // 2
    return b"\x5f" + enc(data[:half]) + enc(data[half:]) + b"\xff"


# Transaction ids of `MsgHasTx` that the eras' decoders refuse (#924): the hard-fork combinator's
# `decodeNS` reads a definite list of two and a `Word8` era index of one of the eight eras; Byron's
# `decodeByronGenTxId` a definite list of a constructor from 0 to 3 and a definite string of 32
# bytes; a Shelley-based era a string of 32 bytes, chunked only in Dijkstra (decoder version 12)
# (ouroboros-consensus 82ecba32 `HardFork/Combinator/Serialisation/SerialiseNodeToClient.hs:369-374`,
# `Common.hs:420-426`, `Byron/Ledger/Mempool.hs:368-379`, `Shelley/Node/Serialisation.hs:346-351`).
# Each must end the connection on both nodes. Raw bytes, so that every form is sent as written.
ABSENT_ID = b"\x11" * 32
REFUSED_IDS = {
    "conway-28-byte-id": b"\x82\x06\x58\x1c" + b"\x11" * 28,
    "byron-bare-id": b"\x82\x00\x58\x20" + ABSENT_ID,
    "era-8": b"\x82\x08\x58\x20" + ABSENT_ID,
    "era-256": b"\x82\x19\x01\x00\x58\x20" + ABSENT_ID,
    "indefinite-envelope": b"\x9f\x06\x58\x20" + ABSENT_ID + b"\xff",
    "byron-constructor-4": b"\x82\x00\x82\x04\x58\x20" + ABSENT_ID,
    "byron-28-byte-hash": b"\x82\x00\x82\x00\x58\x1c" + b"\x11" * 28,
    "byron-chunked-hash": b"\x82\x00\x82\x00" + chunked(ABSENT_ID),
    "conway-chunked-id": b"\x82\x06" + chunked(ABSENT_ID),
    # Prefixes the decoder fails on before the id ends (cborg judges each token once its head has arrived): the
    # node must end the connection without waiting for the rest.
    "era-8-prefix": b"\x82\x08",
    "envelope-of-3-prefix": b"\x83",
    "byron-constructor-4-prefix": b"\x82\x00\x82\x04",
}
# Ids in forms both decoders read, compared byte for byte: cborg reads an integer and a list length at
# any width of their head.
ACCEPTED_IDS = {
    "wide-era-index": b"\x82\x18\x06\x58\x20" + ABSENT_ID,
    "wide-list-length": b"\x98\x02\x06\x58\x20" + ABSENT_ID,
    "byron-update-vote-id": b"\x82\x00\x82\x03\x58\x20" + ABSENT_ID,
}
# A chunked id under Dijkstra's tag: read by the releases whose `decodeBytes` takes one from decoder version 12, and
# refused by those whose `decodeBytes` is definite (`reads_chunked_ids`).
CHUNKED_ID = {"dijkstra-chunked-id": b"\x82\x07" + chunked(ABSENT_ID)}


def reads_chunked_ids(reference_build):
    """Whether the reference of `--reference-build` `reference_build` (None: the node's default, 11.1) reads a chunked
    id in Dijkstra: `decodeBytes` takes a chunked string from decoder version 12 in cardano-node 11.1.3 and 11.2.4
    (cardano-ledger f649f975 and 29a7d656 `libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs`,
    :355-373 and :358-363), and is `decodeBytesDefinite` in the builds after them (89d02d31, the same file, :358-359)."""
    return reference_build in (None, "11.1", "11.2")


def _has_closes(opener, item):
    """Whether `HasTx` of `item`, on a fresh connection with an acquired snapshot, ends the connection.
    Only an end met while reading the reply, after the snapshot was acquired and the whole request
    written, counts as closed. A failure at any earlier stage (opening, acquiring, or writing the
    request, which a node can only refuse once it has it) is reported with that stage and fails the
    probe. The opener's session deadline bounds a node that neither answers nor closes."""
    stage = "open"
    try:
        with opener() as session:
            stage = "acquire"
            session.acquire_snapshot()
            stage = "send"
            session.send_has_item(item)
            stage = "reply"
            try:
                return {"closed": False, "reply": session.has_reply().hex()}
            except (EOFError, ConnectionResetError, BrokenPipeError):
                return {"closed": True}
    except ntcquery.Deadline as e:
        return {"closed": False, "timedOut": True, "stage": stage, "error": repr(e)}
    except (EOFError, OSError, RuntimeError, AssertionError) as e:
        return {"closed": False, "stage": stage, "error": repr(e)}


def has_tx_ids(open_h, open_s, reads_chunked=True):
    """(report, failures): the ids of `ACCEPTED_IDS` get equal answers from both nodes, each of
    `REFUSED_IDS` ends a connection of its own on both, and the Scala node answers afterwards. `CHUNKED_ID` is
    among the accepted if the reference `reads_chunked` ids, and among the refused if not."""
    accepted = {**ACCEPTED_IDS, **(CHUNKED_ID if reads_chunked else {})}
    refused = {**REFUSED_IDS, **({} if reads_chunked else CHUNKED_ID)}
    report, failures = {"accepted": {}, "refused": {}}, []
    with open_h() as h, open_s() as s:
        h.acquire_snapshot()
        s.acquire_snapshot()
        for label, item in accepted.items():
            rh, rs = h.has_item(item), s.has_item(item)
            report["accepted"][label] = {"reference": rh.hex(), "scala": rs.hex()}
            if rh != rs:
                failures.append(f"HasTx {label}: reference {rh.hex()}, scala {rs.hex()}")
        h.release_snapshot()
        s.release_snapshot()
    for label, item in refused.items():
        row = {"reference": _has_closes(open_h, item), "scala": _has_closes(open_s, item)}
        report["refused"][label] = row
        if not all(result["closed"] for result in row.values()):
            failures.append(f"HasTx {label} did not end the connection on both nodes: {row}")
    with open_s() as s:
        s.acquire_snapshot()
        report["healthyAfterRefusals"] = s.has_tx(ABSENT_ID) == b"\x82\x08\xf4"
    if not report["healthyAfterRefusals"]:
        failures.append("HasTx: the Scala node did not answer after the refused ids")
    return report, failures


# Leading bytes of a LocalTxSubmission transaction that the reference's decoder of `GenTx` fails on before it
# ends (#924): `decodeNS`'s definite list of two and era index, Byron's `MempoolPayload` constructor and a Shelley-based
# era's tag 24 and the head of its definite byte string (ouroboros-consensus 82ecba32 `HardFork/Combinator/Serialisation/Common.hs:420-425`; cardano-ledger
# f649f975 `eras/byron/ledger/impl/src/Cardano/Chain/MempoolPayload.hs:85-93`; ouroboros-network c45735a5
# `ouroboros-network/api/lib/Ouroboros/Network/Block.hs:501-504`). The reference reads the transaction from the
# stream and ends the connection at once; so must the Scala node, without the rest of the message.
REFUSED_SUBMISSIONS = {
    "era-8-prefix": b"\x82\x08",
    "envelope-of-3-prefix": b"\x83",
    "indefinite-envelope-prefix": b"\x9f",
    "byron-constructor-4-prefix": b"\x82\x00\x82\x04",
    "conway-tag-25-prefix": b"\x82\x06\xd8\x19",
    "conway-not-under-tag-24-prefix": b"\x82\x06\x84",
    "conway-chunked-under-tag-24-prefix": b"\x82\x06\xd8\x18\x5f",
}
# Whole transactions the reference's codec refuses (#924): an era index past the last, a Conway transaction not under
# tag 24, and transactions of Conway and of Babbage under tag 24 that their era's decoder refuses. The reference ends
# the connection, with no `MsgRejectTx`; so must the Scala node, as on a prefix.
NOT_A_TRANSACTION = b"\x84\xa0\xa0\xf5\xf6"
REFUSED_WHOLE_SUBMISSIONS = {
    "era-8-whole": b"\x82\x08\xd8\x18\x45" + NOT_A_TRANSACTION,
    "era-255-whole": b"\x82\x18\xff\xd8\x18\x45" + NOT_A_TRANSACTION,
    "conway-not-under-tag-24-whole": b"\x82\x06" + NOT_A_TRANSACTION,
    "conway-malformed-whole": b"\x82\x06\xd8\x18\x45" + NOT_A_TRANSACTION,
    "babbage-malformed-whole": b"\x82\x05\xd8\x18\x41\x00",
}

# Byron's `MempoolPayload` (#924), each kind read out of a recorded block: the transaction (`TxAux`) of mainnet's block
# of epoch 20, slot 1 (a verification-key witness; fixtures/mainnet/README.md), the delegation certificate in the
# header of preprod's first main block, and preprod's proposal for protocol 1.0.0 and its first vote, in the block of
# epoch 0, slot 2,163 (fixtures/preprod/README.md). A path is the index of each item from the block's top level down.
BYRON_RECORDED = {
    "transaction": ("fixtures/mainnet/byron-tx-blocks.hex", 1, (1, 1, 0, 0)),
    "certificate": ("fixtures/preprod/blocks.hex", 1, (1, 0, 3, 3, 1, 0)),
    "proposal": ("fixtures/preprod/blocks.hex", 2, (1, 1, 3, 0, 0)),
    "vote": ("fixtures/preprod/blocks.hex", 2, (1, 1, 3, 1, 0)),
}
BYRON_KINDS = {"transaction": 0, "certificate": 1, "proposal": 2, "vote": 3}


def byron_recorded(root=None):
    """{kind: the original bytes of the recorded payload of that kind} (`BYRON_RECORDED`)."""
    root = root if root is not None else REPO
    found = {}
    for kind, (path, line, steps) in BYRON_RECORDED.items():
        block = bytes.fromhex((root / path).read_text().split()[line])
        ((start, end),) = cborspan.resolve(block, steps)
        found[kind] = block[start:end]
    return found


def _items(item):
    return [item[s:e] for s, e in cborspan.children(item, 0)]


def _list(items):
    """A definite list of fewer than 24 `items`."""
    return bytes([0x80 | len(items)]) + b"".join(items)


def _wide(string):
    """The definite byte string `string` with its length written in two bytes (`59 00 40` for 64): a head that is
    not the shortest for a length below 256."""
    content = cborspan.payload(string, (0, len(string)))
    return b"\x59" + len(content).to_bytes(2, "big") + content


def _byron(kind, payload):
    """A node-to-client `GenTx` of Byron, `[0, [constructor, payload]]`."""
    return b"\x82\x00\x82" + bytes([BYRON_KINDS[kind]]) + payload


def byron_submissions(root=None):
    """(refused, answered), the Byron `GenTx`s sent whole (#924). `answered`: the recorded payload of each kind, and
    the vote with its signature's length written in two bytes, which the reference reads (a `Signature` is read with
    `decodeBytes`), each answered with the era mismatch by both nodes, whose ledgers are past Byron. `refused`: forms
    the decoder of their kind refuses past the payload's envelope, each of which must end the connection: a
    transaction of three items (`enforceSize "TxAux" 2`), a certificate of a negative epoch (`Word64`), a proposal
    whose protocol version's third number is 256 (`Word8`), a vote whose decision is not a `Bool`, and a vote whose
    voter's key has its length in two bytes (`decodeBytesCanonical`, `decCBORXPub`; cardano-ledger f649f975)."""
    p = byron_recorded(root)
    tx, cert, proposal, vote = (_items(p[kind]) for kind in ("transaction", "certificate", "proposal", "vote"))
    answered = {f"byron-{kind}": _byron(kind, payload) for kind, payload in p.items()}
    answered["byron-vote-wide-signature"] = _byron("vote", _list(vote[:3] + [_wide(vote[3])]))
    refused = {
        "byron-transaction-of-3-whole": _byron("transaction", b"\x83" + b"".join(tx) + b"\x00"),
        "byron-certificate-negative-epoch-whole": _byron("certificate", _list([b"\x20"] + cert[1:])),
        "byron-proposal-alt-256-whole": _byron("proposal", _list([b"\x83\x01\x00\x19\x01\x00"] + proposal[1:])),
        "byron-vote-not-bool-whole": _byron("vote", _list(vote[:2] + [b"\x01"] + vote[3:])),
        "byron-vote-wide-voter-key-whole": _byron("vote", _list([_wide(vote[0])] + vote[1:])),
    }
    return refused, answered


def decodes_dijkstra(reference_build):
    """Whether `ntc` sends transactions of Dijkstra, an era after the ledger's, under `--reference-build`
    `reference_build`. cardano-node 11.2.4 reads one and then reads it again as the ledger's (`matchTx`,
    ouroboros-consensus 88ae3dbc `HardFork/Combinator/InjectTxs.hs:215-247`); 11.1.3 answers the era mismatch. The
    later builds read it again too, with a later Dijkstra decoder, which these transactions were not tried on."""
    return reference_build == "11.2"


def dijkstra_refused(tx):
    """{label: `GenTx`} of the Conway transaction `tx` sent as one of Dijkstra with an update proposal in its body,
    key 6, which Dijkstra's decoder does not know (cardano-ledger 29a7d656 `Dijkstra/TxBody.hs:348-470`). The proposal,
    `[{}, 0]`, is one that Babbage's decoder reads, so the key is all that is wrong."""
    body, *rest = _items(tx)
    entries = _items(body)
    changed = head(5, len(entries) // 2 + 1) + b"".join(entries) + b"\x06\x82\xa0\x00"
    return {"dijkstra-update-whole": enc([DIJKSTRA, Tag(24, _list([changed, *rest]))])}


def _submission_closes(opener, item):
    """Whether `MsgSubmitTx` of the bytes `item`, written as they are on a fresh connection, ends it. Only an end met
    while reading the reply counts as closed; a failure before (opening, or writing the message) is reported with
    its stage and fails the probe, and the opener's session deadline bounds a node that neither answers nor
    closes."""
    stage = "open"
    try:
        with opener() as session:
            stage = "send"
            session._send(6, b"\x82\x00" + item)
            stage = "reply"
            try:
                session._recv(6)
                return {"closed": False, "reply": session.last_raw.hex()}
            except (EOFError, ConnectionResetError, BrokenPipeError):
                return {"closed": True}
    except ntcquery.Deadline as e:
        return {"closed": False, "timedOut": True, "stage": stage, "error": repr(e)}
    except (EOFError, OSError, RuntimeError, AssertionError) as e:
        return {"closed": False, "stage": stage, "error": repr(e)}


def submission_prefixes(open_h, open_s, whole=None):
    """(report, failures): each of `REFUSED_SUBMISSIONS`, `REFUSED_WHOLE_SUBMISSIONS` and `whole` (labels to whole
    transactions) ends a connection of its own on both nodes."""
    report, failures = {}, []
    for label, item in {**REFUSED_SUBMISSIONS, **REFUSED_WHOLE_SUBMISSIONS, **(whole or {})}.items():
        row = {"reference": _submission_closes(open_h, item), "scala": _submission_closes(open_s, item)}
        report[label] = row
        if not all(result["closed"] for result in row.values()):
            failures.append(f"LocalTxSubmission {label} did not end the connection on both nodes: {row}")
    return report, failures


def submission_answers(open_h, open_s, items):
    """(report, failures): each of `items` (labels to whole transactions) is answered on a connection of its own by
    both nodes with a `MsgRejectTx`, `[2, reason]`, the same bytes on both."""
    report, failures = {}, []
    for label, item in items.items():
        row = {"reference": _submission_closes(open_h, item), "scala": _submission_closes(open_s, item)}
        replies = {result.get("reply") for result in row.values()}
        row["equal"] = len(replies) == 1 and None not in replies
        report[label] = row
        if not row["equal"] or not row["reference"]["reply"].startswith("8202"):
            failures.append(f"LocalTxSubmission {label} was not answered alike with MsgRejectTx on both nodes: {row}")
    return report, failures


def compare_snapshots(h, s):
    """(comparable, differences): the snapshots compare when slot and transactions agree; then every
    step must be equal."""
    if h["slot"] != s["slot"] or h["txs"] != s["txs"]:
        return False, []
    diffs = [(lh, rh, rs) for (lh, rh), (_, rs) in zip(h["steps"], s["steps"]) if rh != rs]
    return True, diffs


def monitor_rounds(h_session, s_session, until, every=0.02, stats=None, stop=None, reads_chunked=True):
    """Compare snapshots of both nodes, back to back, until `until` (monotonic) or `stop()`."""
    stats = stats if stats is not None else {"rounds": 0, "comparable": 0, "nonEmpty": 0, "differences": [],
                                            "maxTxs": 0}
    stats.setdefault("last", (0, 0))
    while time.monotonic() < until and not (stop and stop()):
        h = snapshot_transcript(h_session, reads_chunked)
        s = snapshot_transcript(s_session, reads_chunked)
        stats["rounds"] += 1
        stats["last"] = (len(h["txs"]), len(s["txs"]))
        comparable, diffs = compare_snapshots(h, s)
        if comparable:
            stats["comparable"] += 1
            if h["txs"]:
                stats["nonEmpty"] += 1
                stats["maxTxs"] = max(stats["maxTxs"], len(h["txs"]))
            for label, rh, rs in diffs:
                stats["differences"].append({"step": label, "slot": h["slot"], "reference": rh.hex(),
                                             "scala": rs.hex()})
            count_held_found(stats, h, s)
        time.sleep(every)
    return stats


def count_held_found(stats, h, s):
    """For each way a held id is asked for (its own era's tag, Babbage's, as a Byron id, chunked in
    Dijkstra), how often both nodes were asked and how often both answered true: what the walk shows
    of the reference's membership beyond the two nodes agreeing."""
    found = stats.setdefault("heldFound", {})
    for (label, rh), (_, rs) in zip(h["steps"], s["steps"]):
        parts = label.split(" ", 2)
        if parts[0] != "has" or not parts[1].isdigit():
            continue
        row = found.setdefault(parts[2] if len(parts) > 2 else "in its own era", {"asked": 0, "bothTrue": 0})
        row["asked"] += 1
        row["bothTrue"] += rh == rs == b"\x82\x08\xf5"


def await_wakes(h_session, s_session, trigger, timeout=60):
    """AwaitAcquire on both nodes after one acquire: `trigger()` changes the mempools (and, a block
    later, the slot); both must answer with a snapshot whose slot is greater than the one held."""
    first = (h_session.acquire_snapshot(), s_session.acquire_snapshot())
    answers = {}

    def wait(key, session):
        try:
            answers[key] = session.await_snapshot()
        except Exception as e:  # noqa: BLE001 - reported below
            answers[key] = repr(e)

    threads = [threading.Thread(target=wait, args=("h", h_session)), threading.Thread(target=wait, args=("s", s_session))]
    for t in threads:
        t.start()
    trigger()
    for t in threads:
        t.join(timeout)
    return first, answers


# ------------------------------------------------------------------ local ChainSync comparison


def follow_blocks(open_session, point, count, deadline, out):
    """Keep every observed block for byte comparison, and a separate canonical sequence for selecting
    future intersections. A rollback removes candidates, never historical byte comparisons."""
    result = {"blocks": out, "rollbacks": 0, "intersect": None, "error": None, "order": [],
              "canonical": [], "first": None}
    try:
        with open_session() as session:
            found = session.find_intersect([point])
            result["intersect"] = found[0]
            if found[0] != 5:
                return result
            while len(out) < count and time.monotonic() < deadline:
                reply, raw = session.request_next()
                if result["first"] is None:
                    # the first instruction after an intersection: a roll-back to the point found, and which point
                    result["first"] = [reply[0], str(reply[1]) if reply[0] == 3 else None]
                if reply[0] == 2:
                    item = block_item(raw)
                    slot, ident = block_point(item)
                    out[ident] = (slot, item)
                    result["order"].append(ident)
                    result["canonical"].append(ident)
                elif reply[0] == 3:
                    result["rollbacks"] += 1
                    rollback = reply[1]
                    retained = next((i + 1 for i, ident in enumerate(result["canonical"])
                                     if rollback == [out[ident][0], ident]), 0)
                    # Origin, the initial intersection and points preceding our observations all
                    # discard the observed suffix. Only a known point retains its ancestors.
                    result["canonical"] = result["canonical"][:retained]
    except Exception as e:  # noqa: BLE001 - reported to the scenario
        result["error"] = repr(e)
    return result


def first_instruction(open_session):
    """The reply to a `RequestNext` on a fresh connection that sent no `FindIntersect`, as `cardano-cli`'s
    `getLocalChainTip` (`query kes-period-info`) sends it: [tag, point] of the instruction, or the error that ended
    the session. The reference's follower starts at `RollBack GenesisPoint`, so it is a roll-back to Origin."""
    try:
        with open_session() as session:
            reply, _ = session.request_next()
            return {"first": [reply[0], str(reply[1]) if reply[0] == 3 else None], "error": None}
    except Exception as e:  # noqa: BLE001 - reported to the scenario
        return {"first": None, "error": repr(e)}


def compare_follow(open_h, open_s, point, count, seconds):
    """Follow both nodes from `point` at once; the blocks sent by both must be equal."""
    deadline = time.monotonic() + seconds
    got = {"h": {}, "s": {}}
    results = {}

    def run(key, opener):
        results[key] = follow_blocks(opener, point, count, deadline, got[key])

    threads = [threading.Thread(target=run, args=("h", open_h)), threading.Thread(target=run, args=("s", open_s))]
    for t in threads:
        t.start()
    for t in threads:
        t.join(seconds + 30)
    common = list(dict.fromkeys(k for k in results["h"]["order"] if k in got["s"]))
    canonical_s = set(results["s"]["canonical"])
    candidates = [k for k in results["h"]["canonical"] if k in canonical_s]
    differing = [k.hex() for k in common if got["h"][k][1] != got["s"][k][1]]
    return {"compared": len(common), "differing": differing,
            "points": [(got["h"][k][0], k.hex()) for k in candidates],
            "reference": {k: v for k, v in results["h"].items() if k not in ("blocks", "order", "canonical")},
            "scala": {k: v for k, v in results["s"].items() if k not in ("blocks", "order", "canonical")},
            "sameFirstInstruction": results["h"]["first"] == results["s"]["first"],
            "referenceBlocks": len(got["h"]), "scalaBlocks": len(got["s"]),
            "bytes": sum(len(got["s"][k][1]) for k in common)}


INTERSECT_NOT_FOUND = 6


def backlog_follow(points, follow):
    """Compare four backlog blocks from a canonical common point. If both nodes have already lost
    that point, retry once from an older candidate; every other result is final evidence."""
    if len(points) < 5:
        return None
    start = len(points) - 5
    candidates = [points[start]]
    if start:
        candidates.append(points[max(0, start - 4)])
    attempted = []
    for slot, ident in candidates:
        comparison = follow((slot, bytes.fromhex(ident)))
        attempted.append({"point": (slot, ident), "comparison": comparison})
        result = {**comparison, "attempts": len(attempted), "attemptResults": list(attempted)}
        symmetric_stale = all(result[key]["intersect"] == INTERSECT_NOT_FOUND
                              and result[key]["error"] is None and result[key]["first"] is None
                              for key in ("reference", "scala"))
        if not (symmetric_stale and result["compared"] == 0 and not result["differing"]
                and result["referenceBlocks"] == result["scalaBlocks"] == 0
                and result["sameFirstInstruction"]):
            break
    return result


def live_follow(take_tip, follow, attempts=5):
    """Follow both nodes from the Scala node's tip, taking a fresh tip while either node no longer has
    it. The tip can be rolled back (a fork switch) before the followers ask for it. The Scala node
    follows the reference node and so trails it: the reference can drop the block first, and then it
    answers IntersectNotFound while the Scala node still serves the block, rolls back and sends the
    new branch, which the reference does not send from there. Nothing is compared in such a round,
    so it is taken again; the rounds taken are recorded as `attempts`. None without a tip."""
    result = None
    for attempt in range(1, attempts + 1):
        tip = take_tip()
        if not tip:
            break
        result = follow(tip)
        result["attempts"] = attempt
        if INTERSECT_NOT_FOUND not in (result["reference"]["intersect"], result["scala"]["intersect"]):
            break
    return result
