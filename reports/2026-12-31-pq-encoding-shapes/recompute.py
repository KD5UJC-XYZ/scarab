#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Checks this report's figures against its published files. Python 3.10+, standard library only.

  python3 recompute.py             check the TSVs, the eight transactions and the README (exit 1 on a difference)
  python3 recompute.py --markdown  print the generated tables and statements as the README carries them

Inputs, all in this directory:
  transactions.tsv        the 58 transactions: shape, group, encoding, bytes_present (hex strings that occur in the
                          submitted bytes), tx id, bytes, fee, slot, block, block hash, issuer tag
  transactions/*.cbor     one submitted transaction per group, named by its shape
  block.tsv               the block of slot 1108414, from our producer's log
  block-transactions.tsv  that block's transactions in order

Rules:
  - the size the ledger charges for is one byte less than the serialized transaction; the minimum fee is
    minFeeA x size + minFeeB with minFeeA 44 and minFeeB 155,381; every listed fee must equal it;
  - a published transaction must hash (Blake2b-256 of its original body bytes) to its row's tx id, have its row's
    length, carry its row's fee in body key 2 and contain every hex excerpt of its row's bytes_present;
  - a published two-signatures transaction must hold two key witnesses with equal key bytes and different signature bytes.

It does not query the network, so slots, blocks, hashes and tags are checked for consistency only.
"""
import csv
import hashlib
import sys
from datetime import datetime
from collections import Counter
from pathlib import Path

D = Path(__file__).resolve().parent
MIN_FEE_A, MIN_FEE_B, MAX_TX = 44, 155381, 65536
GROUPS = [("plain", "plain payments (funding and a baseline)"), ("width", "integer and length widths"),
          ("indefinite", "indefinite-length containers and chunked strings"), ("order", "ordering, duplicates and set tags"),
          ("auxiliary", "auxiliary data forms"), ("numbers", "big numbers"), ("padding", "padding and redundancy"),
          ("boundary", "exact boundaries")]
errors = []


def need(ok, msg):
    if not ok:
        errors.append(msg)


def tsv(name):
    with open(D / name, newline="") as f:
        return list(csv.DictReader(f, delimiter="\t"))


def head(b, i):
    major, info, i = b[i] >> 5, b[i] & 31, i + 1
    if info < 24:
        return major, info, i
    if info == 31:
        return major, None, i
    n = 1 << (info - 24)
    return major, int.from_bytes(b[i:i + n], "big"), i + n


def skip(b, i):
    """The index after the CBOR item at i."""
    major, v, i = head(b, i)
    if major in (0, 1, 7):
        return i
    if major == 6:
        return skip(b, i)
    if v is None:
        while b[i] != 0xFF:
            i = skip(b, i)
        return i + 1
    if major in (2, 3):
        return i + v
    for _ in range(v * (2 if major == 5 else 1)):
        i = skip(b, i)
    return i


def body_of(tx):
    major, n, i = head(tx, 0)
    if (major, n) != (4, 4):
        raise ValueError("not a four-element transaction")
    j = skip(tx, i)
    end = j
    for _ in range(3):
        end = skip(tx, end)
    if end != len(tx):
        raise ValueError("trailing bytes")
    return tx[i:j]


def decode(b, i):
    """The item at i and the index after it: int, bytes, str, list, list of pairs for a map, ("tag", n, item)."""
    major, v, j = head(b, i)
    if major == 0:
        return v, j
    if major == 1:
        return -1 - v, j
    if major in (2, 3):
        if v is None:
            parts = []
            while b[j] != 0xFF:
                p, j = decode(b, j)
                parts.append(p)
            return (b"" if major == 2 else "").join(parts), j + 1
        raw = b[j:j + v]
        return (raw if major == 2 else raw.decode()), j + v
    if major == 6:
        item, j = decode(b, j)
        return ("tag", v, item), j
    if major == 7:
        return ("simple", v), j
    items = []
    count = v * (2 if major == 5 else 1) if v is not None else None
    while (b[j] != 0xFF) if count is None else (len(items) < count):
        item, j = decode(b, j)
        items.append(item)
    if count is None:
        j += 1
    return (list(zip(items[::2], items[1::2])) if major == 5 else items), j


def untag(x):
    return x[2] if isinstance(x, tuple) and x[0] == "tag" else x


def n(x):
    return f"{int(x):,}"


def ada(lovelace):
    return f"{lovelace // 1_000_000:,}.{lovelace % 1_000_000:06d}"


TX = tsv("transactions.tsv")
BLOCK = {r["field"]: r["value"] for r in tsv("block.tsv")}
BTX = tsv("block-transactions.tsv")


def checks():
    need(len(TX) == 58, f"{len(TX)} transactions, not 58")
    need(len({r["txid"] for r in TX}) == len(TX) and len({r["shape"] for r in TX}) == len(TX), "a tx id or shape repeats")
    known = {g for g, _ in GROUPS}
    last = (0, 0)
    for r in TX:
        s = r["shape"]
        need(r["group"] in known, f"{s}: unknown group")
        need(int(r["fee"]) == MIN_FEE_A * (int(r["bytes"]) - 1) + MIN_FEE_B, f"{s}: the fee is not the minimum fee")
        need(int(r["bytes"]) <= MAX_TX, f"{s}: over maxTxSize")
        need(len(r["txid"]) == 64 and len(r["block_hash"]) == 64, f"{s}: hash length")
        need(r["issuer_tag"] in ("67", "69"), f"{s}: tag")
        need((int(r["slot"]), int(r["block"])) > last and int(r["block"]) > last[1], f"{s}: slot or block not ascending")
        last = (int(r["slot"]), int(r["block"]))
        for h in r["bytes_present"].split():
            bytes.fromhex(h)
    need(len({r["block_hash"] for r in TX}) == len(TX), "two listed transactions share a block")
    files = sorted((D / "transactions").glob("*.cbor"))
    by = {r["shape"]: r for r in TX}
    need(Counter(by[f.stem]["group"] for f in files) == Counter(g for g, _ in GROUPS), "not one published transaction per group")
    for f in files:
        r, tx = by[f.stem], f.read_bytes()
        need(len(tx) == int(r["bytes"]), f"{f.name}: length")
        body = body_of(tx)
        need(hashlib.blake2b(body, digest_size=32).hexdigest() == r["txid"], f"{f.name}: tx id")
        need(dict(decode(body, 0)[0]).get(2) == int(r["fee"]), f"{f.name}: fee field")
        if f.stem.startswith("two-signatures"):
            wits = untag(dict(decode(tx, 1 + len(body))[0])[0])
            need(len(wits) == 2 and wits[0][0] == wits[1][0] and wits[0][1] != wits[1][1], f"{f.name}: not one key with two signatures")
        for h in r["bytes_present"].split():
            need(bytes.fromhex(h) in tx, f"{f.name}: {h} does not occur")
    need(len(BTX) == int(BLOCK["transactions"]), "block transaction count")
    ours = [r for r in BTX if r["sent_by_this_run"] == "yes"]
    for r in ours:
        need((r["bytes"], r["fee"]) == (ours[0]["bytes"], ours[0]["fee"]), f"block tx {r['position']}: size or fee differs")
        need(int(r["fee"]) == MIN_FEE_A * (int(r["bytes"]) - 1) + MIN_FEE_B, f"block tx {r['position']}: fee")
    need(sum(int(r["bytes"]) for r in ours) < int(BLOCK["body_bytes"]) <= int(BLOCK["max_block_body_bytes"]), "block body size")
    need(not {r["txid"] for r in BTX} & {r["txid"] for r in TX}, "a block transaction is also a listed shape")
    need(int(BLOCK["forge_prepared_ms"]) < int(BLOCK["forged_ms"]) < int(BLOCK["adopted_ms"]), "forge order")


def generated():
    out = ["| Group | Transactions | Bytes, least to greatest | In blocks with tag 69 | In blocks with tag 67 |", "|---|---:|---:|---:|---:|"]
    for g, label in GROUPS:
        rs = [r for r in TX if r["group"] == g]
        sizes = sorted(int(r["bytes"]) for r in rs)
        tags = Counter(r["issuer_tag"] for r in rs)
        out.append(f"| `{g}`: {label} | {len(rs)} | {n(sizes[0])} to {n(sizes[-1])} | {tags['69']} | {tags['67']} |")
    tags = Counter(r["issuer_tag"] for r in TX)
    out.append(f"| all | {len(TX)} | {n(min(int(r['bytes']) for r in TX))} to {n(max(int(r['bytes']) for r in TX))} | {tags['69']} | {tags['67']} |")
    slots = [int(r["slot"]) for r in TX]
    fees = sum(int(r["fee"]) for r in TX)
    out.append(f"The {len(TX)} transactions are in {len({r['block_hash'] for r in TX})} blocks, slots {n(slots[0])} to {n(slots[-1])}: "
               f"{tags['69']} blocks carry tag 69 and {tags['67']} carry tag 67. "
               f"Each fee equals the minimum fee; together they paid {ada(fees)} ada.")
    need(sum(1 for r in TX if int(r["bytes"]) == 65532) == 3, "not three transactions of 65,532 bytes")
    out.append(f"Three submitted transactions were 65,532 bytes each (65,531 fee-size bytes). The network's `maxTxSize` was {n(MAX_TX)} bytes")
    ours = [r for r in BTX if r["sent_by_this_run"] == "yes"]
    b = BLOCK
    out.append(f"Block {n(b['block'])} at slot {n(b['slot'])} (`{b['hash']}`, tag {b['issuer_tag']}) holds {b['transactions']} transactions, "
               f"{len(ours)} of them submitted by this run, each {n(ours[0]['bytes'])} bytes with a fee of {ada(int(ours[0]['fee']))} ada. "
               f"Its body is {n(b['body_bytes'])} bytes of the {n(b['max_block_body_bytes'])} allowed "
               f"({100 * int(b['body_bytes']) / int(b['max_block_body_bytes']):.1f}%); the whole block is {n(b['block_bytes'])} bytes.")
    out.append(f"Our producer log recorded preparation at +{b['forge_prepared_ms']} ms, forging at +{b['forged_ms']} ms "
               f"and local adoption at +{b['adopted_ms']} ms from slot start.")
    first, last, start = (datetime.fromisoformat(b[k].replace("Z", "+00:00")) for k in ("submitted_first_utc", "submitted_last_utc", "slot_start_utc"))
    out.append(f"The {len(ours)} were submitted within {(last - first).total_seconds():.3f} s, the last {(start - last).total_seconds():.3f} s before the slot started.")
    by = {r["shape"]: r for r in TX}
    for f in sorted((D / "transactions").glob("*.cbor")):
        out.append(f"| `transactions/{f.name}` | `{by[f.stem]['group']}` | {n(by[f.stem]['bytes'])} | `{by[f.stem]['txid'][:16]}…` |")
    return out


def main():
    checks()
    lines = generated()
    if "--markdown" in sys.argv:
        print("\n".join(lines))
    else:
        readme = (D / "README.md").read_text()
        for line in lines:
            need(line in readme, f"README lacks: {line[:90]}")
    for e in errors:
        print("DIFFERENCE:", e)
    if errors:
        sys.exit(1)
    if "--markdown" not in sys.argv:
        print(f"ok: {len(TX)} transactions, {len(list((D / 'transactions').glob('*.cbor')))} published, block {BLOCK['block']}; the README's figures match")


if __name__ == "__main__":
    main()
