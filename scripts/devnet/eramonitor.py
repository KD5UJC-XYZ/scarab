# SPDX-License-Identifier: Apache-2.0
"""LocalTxMonitor in each Shelley-based era of the `e2e` walk (#934).

Once per era, from a wallet of the load, on the Scala follower's local socket and on the reference's:

* a payment of the era, submitted to both, is listed by `NextTx` under the era's index, and the two nodes list the
  same bytes (`tip`);
* from Allegra, a payment written as the era before writes it and submitted under that era's index is taken by both
  and listed under the current era, as the reference's mempool translates it, again the same bytes on both
  (`earlier`);
* before Conway, a payment of the next era, under its index, is refused by both, with the same reply
  (`later`): the hard-fork combinator's era mismatch. A node of a build that reads such a transaction again in the
  ledger's era (`nodebuilds.EraQueries.rereads_later`, cardano-node 11.2.4) refuses only one that era cannot read, and
  takes the others, which both nodes then list under the current era with the same bytes. There the payment goes to
  the reference first: sent to the Scala node first, its relayed copy reaches the reference before the direct one.

Each snapshot is acquired right after its submission, before a block can take the transaction; a payment that a
block or the relay brought to a node first shows nothing, and the check is made again with a new one, `ATTEMPTS` in
all. The row then says why (`raced`). Such a node refuses the payment for its spent inputs and for nothing else
(`only_spent`), and lists the payment or has it on its chain (`has_on_chain`); any other refusal fails the check at
once. A check none of the payments observed is `notObserved`: incomplete, never a pass (CNF-2). The walk waits for the
reference to take each payment in a block, so that the load's next transactions see its output spent.
"""
from functools import partial

from . import compare, eratx
from .ntcqueries import eset
from .ntcquery import acquired_shelley_era, decode, decode_all
from .eraload import MAGIC
from .ntclocal import Session, raw_tx_id

ORDER = ["shelley", "allegra", "mary", "alonzo", "babbage", "conway"]
INDEX = {era: i + 1 for i, era in enumerate(ORDER)}
ATTEMPTS = 5  # payments a check may take: a block or the relay can reach a node before the check does
DONE = b"\x81\x06"  # MsgReplyNextTx with no transaction


def listed(session):
    """The `NextTx` items of a fresh snapshot of `session`, each the raw `[era, #6.24(tx)]`, by transaction id."""
    session.acquire_snapshot()
    items = {}
    while True:
        raw = session.next_tx()
        if raw == DONE:
            break
        item = raw[2:]
        value, _ = decode(item, 0)
        items[raw_tx_id(value[1].value).hex()] = item
    session.release_snapshot()
    return items


def item_era(item):
    """The era index of a `NextTx` item."""
    value, _ = decode(item, 0)
    return value[0]


def is_era_mismatch(reply):
    """Whether a refusal is the hard-fork combinator's, which names two eras, `[[index, name], [index, name]]`; a
    ledger's is a list of one."""
    return reply[:1] == b"\x82"


# Where a ledger's failure list names the UTxO rule's failures: the tags that lead to that rule, and in it the tags of
# `BadInputsUTxO` and `ValueNotConservedUTxO`, which an unknown input also causes (cardano-ledger 29a7d656, the
# `EncCBOR` instances of each era's `Rules/Ledger.hs`, `Utxow.hs` and `Utxo.hs`).
UTXO_FAILURES = {**dict.fromkeys(("shelley", "allegra", "mary"), ((0, 4), 0, 5)), "alonzo": ((0, 0, 4), 0, 5),
                 "babbage": ((0, 2, 1), 0, 5), "conway": ((1, 0), 1, 6)}
# Conway's mempool rule answers a payment whose inputs are all spent before any other (`Conway/Rules/Mempool.hs`)
MEMPOOL_SPENT = [7, "All inputs are spent. Transaction has probably already been included"]


def payment_inputs(tx):
    """The inputs of a transaction, as (id, index) pairs."""
    return {(txid, ix) for txid, ix in decode_all(tx)[0][0]}


def only_spent(reply, era, inputs):
    """Whether a refusal says that inputs of the payment (`inputs`) are not in the UTxO of `era`'s ledger, and nothing
    that does not follow from it: what a node answers that met the payment before, or that has yet to see the block its
    input is from."""
    ledger, failures = decode_all(reply)[0] if reply[:1] == b"\x81" else (None, [])
    if ledger != INDEX[era]:
        return False
    if era == "conway" and failures == [MEMPOOL_SPENT]:
        return True
    path, bad_inputs, unbalanced = UTXO_FAILURES[era]
    named = set()
    for failure in failures:
        for tag in path:
            if failure[0] != tag:
                return False
            failure = failure[1]
        if failure[0] == bad_inputs:
            named |= {(txid, ix) for txid, ix in failure[1]}
        elif failure[0] != unbalanced:
            return False
    return bool(named) and named <= inputs


def bytes_differ(scala, reference):
    return f"the listed bytes differ: Scala {scala.hex()[:200]}, reference {reference.hex()[:200]}"


def judge_reread(era, scala, reference, reply_scala, reply_reference, inputs, on_chain):
    """What became of a later era's payment, sent to a reference that reads it again in the ledger's era and then to
    the Scala node: (refused alike, why it was not observed or None, problems). `scala` and `reference` are the item
    each lists for it, or None, and `on_chain` as in `judge`."""
    if reply_reference is not None and reply_scala is not None:
        if reply_scala != reply_reference:
            return True, None, [f"the replies differ: Scala {reply_scala.hex()}, reference {reply_reference.hex()}"]
        return True, None, [] if is_era_mismatch(reply_reference) else [f"refused by the ledgers, not for its era: {reply_reference.hex()}"]
    if reply_reference is not None:
        return False, None, [f"accepted by the Scala node, refused by the reference: {reply_reference.hex()}"]
    if reply_scala is not None:
        if is_era_mismatch(reply_scala):  # the combinator answers this before any ledger sees the payment
            return False, None, [f"accepted by the reference, refused for its era by the Scala node: {reply_scala.hex()}"]
        # its ledger refuses a payment it was relayed, or whose input a block that holds it has spent, before the
        # payment's own submission; the same reply to a payment it had not met shows nothing else, so this is no pass
        if scala is not None and reference is not None and scala != reference:
            return False, None, [bytes_differ(scala, reference)]
        if not only_spent(reply_scala, era, inputs) or scala is None and not on_chain("Scala node"):
            return False, None, [f"accepted by the reference, refused by the Scala node: {reply_scala.hex()}"]
        return False, f"the Scala node's ledger refused the payment, which it had met before: {reply_scala.hex()}", []
    if scala is None or reference is None:
        return False, "a block took the payment before a node listed it", []
    problems = [] if scala == reference else [bytes_differ(scala, reference)]
    if item_era(reference) != INDEX[era]:
        problems.append(f"the reference lists it under era {item_era(reference)}, not {era}'s")
    return False, None, problems


def judge(era, kind, txid, scala, reference, reply_scala=None, reply_reference=None, rereads=False, inputs=frozenset(),
          on_chain=lambda node: False):
    """The verdict of one check (`tip`, `earlier` or `later`) as a dict: `passed`, `failed` with its problems, or
    `notObserved` (a node did not list the transaction, or both list it in another era than the check is about). A node
    may refuse the payment for spent inputs alone, when it had met it before: when it lists it or has it `on_chain`.
    `scala` and `reference` are the items each listed by id; `rereads`: the reference reads a later era's transaction
    again in the ledger's era; `inputs`: the payment's (`payment_inputs`); `on_chain`: whether the chain of a node, by
    its name here, has it."""
    row = {"era": era, "kind": kind, "tx": txid}
    problems = []
    if kind == "later" and rereads:
        ours, theirs = scala.get(txid), reference.get(txid)
        refused, unobserved, problems = judge_reread(era, ours, theirs, reply_scala, reply_reference, inputs, on_chain)
        row.update(accepted=not refused, reply=None if reply_reference is None else reply_reference.hex())
        if unobserved is not None:
            row.update(verdict="notObserved", reason=unobserved)
            return row
        if not refused and not problems:
            row.update(listedEra=item_era(theirs), itemBytes=len(theirs))
    elif kind == "later":
        if reply_scala is None or reply_reference is None:
            problems.append(f"accepted: Scala {reply_scala is None}, reference {reply_reference is None}")
        elif reply_scala != reply_reference:
            problems.append(f"the replies differ: Scala {reply_scala.hex()}, reference {reply_reference.hex()}")
        row["reply"] = None if reply_reference is None else reply_reference.hex()
    else:
        ours, theirs = scala.get(txid), reference.get(txid)
        replies = {"Scala node": reply_scala, "reference": reply_reference}
        held = {"Scala node": ours, "reference": theirs}
        problems += [f"the {node} refused the payment: {reply.hex()}" for node, reply in replies.items()
                     if reply is not None and not (only_spent(reply, era, inputs)
                                                   and (held[node] is not None or on_chain(node)))]
        if ours is None or theirs is None:
            row.update(scalaListed=ours is not None, referenceListed=theirs is not None)
            if not problems:
                row["verdict"] = "notObserved"
                return row
        else:
            row["listedEra"] = item_era(theirs)
            if ours != theirs:
                problems.append(bytes_differ(ours, theirs))
            row["itemBytes"] = len(theirs)
            if not problems and item_era(theirs) != INDEX[era]:  # the chain left the era before the snapshots
                row.update(verdict="notObserved",
                           reason=f"both nodes list it under era {item_era(theirs)}, not {era}'s")
                return row
    row["verdict"] = "failed" if problems else "passed"
    if problems:
        row["problems"] = problems
    return row


def payment(load, era, wallet, written):
    """A payment of `wallet` to itself written as `written` writes it, in the chain's era `era`, not submitted: its
    bytes and id, or None."""
    return load.act(era, f"monitor-{written}-in-{era}", wallet, [(wallet.address, 2_000_000, None, {})],
                    build_only=written)


def exchange(scala_socket, reference_socket, name, index, tx, reference_first=False):
    """Submit `tx` under the era index `index` to the Scala node, then to the reference, each followed at once by a
    snapshot, or with `reference_first` to the reference, then to the Scala node, then both snapshots: the two
    replies (None for an acceptance) and the two listings."""
    with Session(None, scala_socket, MAGIC, host=True) as s, \
            Session(f"{name}-ref", reference_socket, MAGIC) as r:
        if reference_first:
            reply_reference = r.submit(tx, index)
            reply_scala = s.submit(tx, index)
            reference, scala = listed(r), listed(s)
        else:
            reply_scala = s.submit(tx, index)
            scala = listed(s)
            reply_reference = r.submit(tx, index)
            reference = listed(r)
    return reply_scala, reply_reference, scala, reference


def has_on_chain(scala_socket, reference_socket, name, txid, node):
    """Whether the chain of `node`, a name of `judge`'s, has the payment `txid`: its first output is in the UTxO at the
    node's tip, as nothing spends it before the walk's next payment. (The follower keeps no chain database here and
    serves the last `k` blocks alone, some seconds on this cluster: it cannot be asked for the block.)"""
    container, socket = (None, scala_socket) if node == "Scala node" else (f"{name}-ref", reference_socket)
    with Session(container, socket, MAGIC, host=container is None) as session:
        session.acquire()
        era = acquired_shelley_era(session)
        output = (bytes.fromhex(txid), 0)
        return output in session.ledger_query(era, [15, eset([list(output)], era)])


def walk(load, era, scala_socket, reference_socket=None, rereads=False):
    """The checks of `era` (a name of `ORDER`), appended to `load.monitor_evidence`; `rereads` as in `judge`."""
    reference_socket = reference_socket or compare.reference_socket()
    wallet = load.wallets[0]
    position = ORDER.index(era)
    checks = [("tip", era)]
    if position > 0:
        checks.append(("earlier", ORDER[position - 1]))
    if era != "conway":
        checks.append(("later", ORDER[position + 1]))
    for kind, written in checks:
        row, raced = None, []  # why each payment before the last was not observed
        for attempt in range(ATTEMPTS):
            # a later era's transaction is one of the chain's own once the chain has entered that era
            if load.reading().get("era", "").lower() != era:
                row = {"era": era, "kind": kind, "verdict": "notObserved", "reason": "the chain left the era"}
                break
            built = payment(load, era, wallet, written)
            if built is None:
                row = {"era": era, "kind": kind, "verdict": "notObserved", "reason": "no payment could be built"}
                break
            tx, txid = built
            reread = rereads and kind == "later"
            reply_scala, reply_reference, scala, reference = exchange(
                scala_socket, reference_socket, load.name, INDEX[written], tx, reference_first=reread)
            row = judge(era, kind, txid, scala, reference, reply_scala, reply_reference, rereads=reread,
                        inputs=payment_inputs(tx),
                        on_chain=partial(has_on_chain, scala_socket, reference_socket, load.name, txid))
            if kind != "later" or reread and row["accepted"]:
                load.confirm(txid)
            if row["verdict"] != "notObserved":
                break
            if attempt + 1 < ATTEMPTS:
                raced.append(row.get("reason", "a node did not list the payment"))
        if raced:
            row["raced"] = raced
        load.monitor_evidence.append(row)
        load.log({"monitor": row})


def kinds(era):
    """The checks of `era`."""
    return {"tip"} | ({"earlier"} if era != "shelley" else set()) | ({"later"} if era != "conway" else set())


def failures(evidence):
    """The run's failures of the walk: each failed check."""
    return [f"LocalTxMonitor {r['era']} {r['kind']}: {'; '.join(r.get('problems', []))}"
            for r in evidence if r["verdict"] == "failed"]


def incomplete(evidence, eras):
    """Each era of `eras` (the Shelley-based ones the run walked) with a check of its kinds that never passed: not a
    failure, and not a pass either (CNF-2)."""
    out = []
    for era in eras:
        passed = {r["kind"] for r in evidence if r["era"] == era and r["verdict"] == "passed"}
        if kinds(era) - passed:
            out.append(f"LocalTxMonitor {era}: no passed check of {', '.join(sorted(kinds(era) - passed))}")
    return out
