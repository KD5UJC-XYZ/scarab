#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Checks this report's tables and byte statements against its published files. Python 3.10+, standard library only.

  python3 recompute.py             check the vectors, the transactions, the TSVs and the README (exit 1 on a difference)
  python3 recompute.py --markdown  print the tables and the generated statements as the README carries them

Inputs, all in this directory:
  vectors/*.json                     test vectors; the key object and chain code suffice (checked by derive.py)
  transactions/vec-*-?in.cbor        four lab spends of the ML-DSA-44 vector's children
  transactions/public-*.cbor         spends of the vectors' children on the public network, as submitted
  measurements/lab-transactions.tsv  the listed transactions of the two local runs
  measurements/lab-refusals.tsv      the test cases both implementations refused
  measurements/lab-final-tips.tsv    each node's block count and tip at the end of each run
  measurements/public-transactions.tsv  the transactions on the public network
  measurements/lab-parameters.tsv    the network settings and protocol parameters used here

Rules:
  - the size the ledger charges for is 1 + body + witness set + auxiliary data bytes, one byte less than the serialized
    transaction;
  - the minimum fee is minFeeA x size + minFeeB + ceiling(priceMemory x memory + priceSteps x steps), the execution units
    summed over the transaction and rounded once; the recorded fee is the amount in the body and is compared with it;
  - a table cell stands for every unannotated transaction of its scheme, variant and input count; they must all have one
    size and one fee.

It does not regenerate key pairs, replay the network or check the README's prose.
"""
import csv
import hashlib
import math
import sys
from fractions import Fraction
from pathlib import Path

import derive

D = Path(__file__).resolve().parent
SCHEMES = [("mldsa44", "ML-DSA-44"), ("fndsa512", "FN-DSA-512"), ("slhdsa128s", "SLH-DSA-SHA2-128s")]
VARIANTS = [("plain", "one key address"), ("index", "index script"), ("salted", "salted script"), ("plutus", "indexed Plutus V3 script"),
            ("per-child", "per-child keys")]
errors = []


def need(ok, msg):
    if not ok:
        errors.append(msg)


def tsv(name):
    with open(D / "measurements" / name, newline="") as f:
        return list(csv.DictReader(f, delimiter="\t"))


PARAM = {r["parameter"]: r["value"] for r in tsv("lab-parameters.tsv")}
MIN_FEE_A, MIN_FEE_B, MAX_TX, KEY_DEPOSIT = (int(PARAM[k]) for k in ("minFeeA", "minFeeB", "maxTxSize", "keyDeposit"))
PRICE_MEM, PRICE_STEPS = Fraction(PARAM["priceMemory"]), Fraction(PARAM["priceSteps"])


def min_fee(r):
    return MIN_FEE_A * int(r["size"]) + MIN_FEE_B + math.ceil(PRICE_MEM * int(r["ex_mem"]) + PRICE_STEPS * int(r["ex_steps"]))


def n(v):
    return f"{int(v):,}"


# ---- CBOR, just enough for these transactions (definite lengths)

def head(b, i):
    ai, mt = b[i] & 31, b[i] >> 5
    if ai < 24:
        return mt, ai, i + 1
    w = 1 << (ai - 24)
    return mt, int.from_bytes(b[i + 1:i + 1 + w], "big"), i + 1 + w


def end(b, i):
    mt, v, j = head(b, i)
    if mt in (0, 1, 7):
        return j
    if mt in (2, 3):
        return j + v
    if mt == 6:
        return end(b, j)
    for _ in range(v * (2 if mt == 5 else 1)):
        j = end(b, j)
    return j


def items(b, i):
    mt, v, j = head(b, i)
    if mt == 6:
        mt, v, j = head(b, j)
    out = []
    for _ in range(v * (2 if mt == 5 else 1)):
        k = end(b, j)
        out.append((j, k))
        j = k
    return out


def entries(b, i):
    """a map's entries by unsigned key"""
    kv = items(b, i)
    return {head(b, kv[k][0])[1]: kv[k + 1] for k in range(0, len(kv), 2)}


def parse(tx):
    body, wits, _, aux = items(tx, 0)
    bm, wm = entries(tx, body[0]), entries(tx, wits[0])
    inputs = [(tx[items(tx, s)[0][0] + 2:items(tx, s)[0][1]], head(tx, items(tx, s)[1][0])[1]) for s, _ in items(tx, bm[0][0])]
    (ks, ke), (ss, se) = items(tx, items(tx, wm[0][0])[0][0])
    key_object = tx[head(tx, ks)[2]:ke]
    return {"size": 1 + body[1] - body[0] + wits[1] - wits[0] + aux[1] - aux[0], "fee": head(tx, bm[2][0])[1], "inputs": inputs,
            "witnesses": len(items(tx, wm[0][0])), "key_object": key_object, "scripts": [tx[s:e] for s, e in items(tx, wm[1][0])],
            "validity_start": head(tx, bm[8][0])[1] if 8 in bm else None}


# ---- checks

def check_rows(rows):
    for r in rows:
        size, over = int(r["size"]), int(r["fee"]) - min_fee(r)
        need(over == (int(r["inputs"]) if r["variant"] == "plutus" else 0), f"{r['case']}: fee is {over} above the minimum")
        need(int(r["tx_bytes"]) == size + 1, f"{r['case']}: bytes")
        if r["result"] == "in a block":
            need(r["nodes_holding"] == "5" and r["forged_by"] in ("Dingo", "Scarab"), f"{r['case']}: not on five nodes")
        else:
            need(size > MAX_TX, f"{r['case']}: not submitted, yet within maxTxSize")


def fee_statement(rows):
    pl = [r for r in rows if r["variant"] == "plutus"]
    return [f"- {len(rows) - len(pl)} of the {len(rows)} listed fees equal the minimum; the {len(pl)} Plutus fees are 1 lovelace per input above it "
            f"(execution fee {min_fee(pl[0]) - MIN_FEE_A * int(pl[0]['size']) - MIN_FEE_B} for one input)."]


def cell(rows, scheme, variant, inputs):
    got = {(int(r["tx_bytes"]), int(r["fee"])) for r in rows
           if r["kind"] == "spend" and (r["scheme"], r["variant"], int(r["inputs"])) == (scheme, variant, inputs)
           and r["note"] in ("", "exceeds maxTxSize 65536")}
    need(len(got) <= 1, f"{scheme} {variant} {inputs}: several sizes {sorted(got)}")
    return next(iter(got)) if got else None


def count(rows, scheme, variant, inputs):
    rs = [r for r in rows if r["kind"] == "spend" and (r["scheme"], r["variant"], int(r["inputs"])) == (scheme, variant, inputs) and r["note"] == ""]
    return sum(r["submitted_to"] == "Scarab" for r in rs), sum(r["submitted_to"] == "Dingo" for r in rs)


def spend_table(rows):
    out = ["| Scheme | Funds at | 1 input: bytes | fee | over one key address | 2 inputs: bytes | fee | over one key address | Baseline submissions to Scarab + Dingo (unannotated rows) |",
           "|---|---|---:|---:|---:|---:|---:|---:|---:|"]
    for scheme, name in SCHEMES:
        base = {k: cell(rows, scheme, "plain", k) for k in (1, 2)}
        for variant, label in VARIANTS:
            c = {k: cell(rows, scheme, variant, k) for k in (1, 2)}
            if not c[1]:
                continue
            s = [sum(x) for x in zip(count(rows, scheme, variant, 1), count(rows, scheme, variant, 2))]
            d = ["" if variant == "plain" else f"+{n(c[k][0] - base[k][0])} B, +{n(c[k][1] - base[k][1])}" for k in (1, 2)]
            out.append(f"| {name} | {label} | {n(c[1][0])} | {n(c[1][1])} | {d[0]} | {n(c[2][0])} | {n(c[2][1])} | {d[1]} | {s[0]} + {s[1]} |")
    return out


def curve_table(rows):
    out = ["| Scheme | Inputs | Salted script: bytes | fee | Per-child keys: bytes | fee | Per-child ÷ salted, bytes |", "|---|---:|---:|---:|---:|---:|---:|"]
    for scheme, name in SCHEMES:
        for k in (1, 2, 5, 20):
            a, c = cell(rows, scheme, "salted", k), cell(rows, scheme, "per-child", k)
            over = " (not submitted: over maxTxSize)" if c[0] - 1 > MAX_TX else ""
            out.append(f"| {name} | {k} | {n(a[0])} | {n(a[1])} | {n(c[0])}{over} | {n(c[1])} | {c[0] / a[0]:.2f} |")
    return out


def growth(rows):
    per = set()
    for scheme, _ in SCHEMES:
        c = {k: cell(rows, scheme, "salted", k)[0] for k in (1, 2, 5, 20)}
        per |= {Fraction(c[b] - c[a], b - a) for a, b in ((1, 2), (2, 5), (5, 20), (1, 20))}
    need(all(107 <= x <= 108 for x in per), f"growth per salted child: {sorted(per)}")
    salted = [r for r in rows if r["kind"] == "spend" and r["variant"] == "salted"]
    w = {k: sum(r["witnesses"] == k for r in salted) for k in ("1", "2")}
    need(w["1"] + w["2"] == len(salted), "salted witness counts")
    return [f"- Across the measured 1-, 2-, 5- and 20-input transactions, growth averaged 107–108 bytes per additional distinct salted child.",
            f"- The {len(salted)} listed salted spends comprise {w['1']} with one witness and {w['2']} with two."]


def stake_table(rows):
    r = {x["case"]: x for x in rows}
    sh, pc = r["stakereg-shared"], r["stakereg-perchild"]
    db, df = int(pc["tx_bytes"]) - int(sh["tx_bytes"]), int(pc["fee"]) - int(sh["fee"])
    spends = sorted(int(x["slot"]) for x in rows if x["case"].startswith("A2-m44-perchild"))
    need(max(spends) < int(pc["slot"]), "per-child spends did not precede the registration")
    return ["| Stake part of a child address | Registration and delegation | Deposit |", "|---|---|---:|",
            "| none (enterprise address) | none | 0 |",
            f"| one salted script for the account | one transaction: {n(sh['tx_bytes'])} B, fee {n(sh['fee'])} | {n(KEY_DEPOSIT)} |",
            f"| one salted script per child | three credentials in one transaction: {n(pc['tx_bytes'])} B, fee {n(pc['fee'])} | {n(KEY_DEPOSIT)} each |",
            "",
            f"- Three credentials cost {db} bytes and {n(df)} lovelace more than one.",
            f"- In this run the per-child spends (slots {spends[0]} and {spends[1]}) preceded registration (slot {pc['slot']})."]


def body_of(raw):
    return raw[1:end(raw, 1)]


def byte_statements(rows):
    """what the published lab transactions of the ML-DSA-44 vector show, as sentences the README carries"""
    v = derive.json.loads((D / "vectors" / "mldsa44.json").read_text())
    kh, key, kids = bytes.fromhex(v["keyHash"]), bytes.fromhex(v["keyObject"]), v["children"]
    t = D / "transactions"
    tx = {c: (t / f"{c}.cbor").read_bytes() for c in ("vec-A2-1in", "vec-A2-2in", "vec-A-1in", "vec-A-2in")}
    by = {r["case"]: r for r in rows}
    for c, raw in tx.items():
        p = parse(raw)
        need((p["size"], p["fee"]) == (int(by[c]["size"]), int(by[c]["fee"])), f"{c}: size or fee differs from the TSV")
        need(hashlib.blake2b(body_of(raw), digest_size=32).hexdigest() == by[c]["txid"], f"{c}: transaction id")
        need(p["key_object"] == key and p["witnesses"] == 1 and raw.count(key) == 1, f"{c}: not exactly one witness, by the vector's key")
        want = [bytes.fromhex(kids[ix]["script" if "A2" in c else "indexVariantScript"]) for _, ix in p["inputs"]]
        need(sorted(p["scripts"]) == sorted(want), f"{c}: revealed scripts differ from the vector's")
        need(raw.count(kh) == len(p["inputs"]), f"{c}: key hash occurrences")
    # kh, read from one revealed index script, yields the scripts of the other indexes
    seen = parse(tx["vec-A-1in"])["scripts"][0][7:35]
    found = sum(derive.index_script(seen, k["index"]).hex() == k["indexVariantScript"] for k in kids)
    need(seen == kh and found == len(kids), "index variant: enumeration from one spend")
    need(parse(tx["vec-A-2in"])["validity_start"] == 2 and parse(tx["vec-A2-2in"])["validity_start"] is None, "validity start")
    return [f"- **One spend** (`vec-A2-1in.cbor`, `vec-A-1in.cbor`): the revealed script carries kh ({tx['vec-A2-1in'].count(kh)} occurrence each), "
            f"the witness carries K ({len(key):,} B, Blake2b-224(K) = kh).",
            f"- **Index script:** kh taken from `vec-A-1in.cbor` gives the scripts of indexes 0 to {found - 1}, equal to the vector's.",
            "- **Salted script:** the revealed script contains one salt. With the chain code, the verifier reproduces the scripts revealed by "
            "the published public spends (below).",
            f"- **Two inputs** (`vec-A2-2in.cbor`, `vec-A-2in.cbor`): one witness; kh occurs {tx['vec-A2-2in'].count(kh)} times, once per revealed script."]


VECTOR = {"mldsa44": "mldsa44.json", "fndsa512": "fndsa.json", "slhdsa128s": "slhdsa.json"}
TAGS = {"69": "Dingo", "67": "Bean"}
WORDS = {7: "seven", 15: "fifteen"}


def ttl_width(raw):
    body = body_of(raw)
    a, _ = entries(body, 0)[3]
    return head(body, a)[2] - a


def public(rows):
    """the public-network transactions: the TSV, the published spends, and the comparison with the lab"""
    pub = tsv("public-transactions.tsv")
    by = {r["case"]: r for r in pub}
    need(len({r["txid"] for r in pub}) == len(pub), "public: a transaction id repeats")
    for r in pub:
        need(int(r["tx_bytes"]) == int(r["size"]) + 1 and int(r["fee"]) == MIN_FEE_A * int(r["size"]) + MIN_FEE_B, f"public {r['case']}: fee is not the minimum")
        need(r["issuer_tag"] in TAGS and len(r["block_hash"]) == 64, f"public {r['case']}: block")
    checked, outputs = 0, {}
    for f in sorted((D / "transactions").glob("public-*.cbor")):
        r = by[f.stem.removeprefix("public-")]
        raw, v = f.read_bytes(), derive.json.loads((D / "vectors" / VECTOR[r["scheme"]]).read_text())
        kh, cc, p = bytes.fromhex(v["keyHash"]), bytes.fromhex(v["chainCode"]), parse(raw)
        need(hashlib.blake2b(body_of(raw), digest_size=32).hexdigest() == r["txid"], f"{f.name}: transaction id")
        need((len(raw), p["fee"], len(p["inputs"])) == (int(r["tx_bytes"]), int(r["fee"]), int(r["inputs"])), f"{f.name}: differs from the TSV")
        need(p["witnesses"] == 1 and p["key_object"] == bytes.fromhex(v["keyObject"]), f"{f.name}: not one witness by the vector's key")
        parent = by["fund-A2-" + r["case"].split("-")[1]]
        need(parent["scheme"] == r["scheme"] and all(i.hex() == parent["txid"] for i, _ in p["inputs"]), f"{f.name}: an input is not an output of {parent['case']}")
        want = [derive.salted_script(kh, derive.salt(cc, kh, derive.ROLE_EXTERNAL, ix)) for _, ix in p["inputs"]]
        need(sorted(p["scripts"]) == sorted(want), f"{f.name}: revealed scripts are not those of the children numbered as the outputs")
        outputs.setdefault(r["scheme"], []).extend(ix for _, ix in p["inputs"])
        checked += 1
    need(len(outputs) == 3 and all(sorted(v) == list(range(8)) for v in outputs.values()), f"published spends do not cover outputs 0-7 per scheme: {outputs}")
    lines, deltas = [], set()
    for r in pub:
        if r["kind"] != "spend" or r["note"]:
            continue
        lab = cell(rows, r["scheme"], r["variant"], int(r["inputs"]))
        d = (int(r["tx_bytes"]) - lab[0], int(r["fee"]) - lab[1])
        if int(r["inputs"]) == 20:
            d20 = d
        else:
            deltas.add(d)
    need(len(deltas) == 1, f"public against lab: several differences {sorted(deltas)}")
    db, df = next(iter(deltas))
    lab_w, pub_w = ttl_width((D / "transactions" / "vec-A2-1in.cbor").read_bytes()), ttl_width((D / "transactions" / "public-A2-v44-1in.cbor").read_bytes())
    need(pub_w - lab_w == db and df == db * MIN_FEE_A, "public against lab: the difference is not the validity end's width")
    issuers = {t: sum(r["issuer_tag"] == t for r in pub) for t in TAGS}
    blocks = {r["block_hash"] for r in pub}
    need(len(blocks) == len(pub) == len({r["block"] for r in pub}) and sum(issuers.values()) == len(pub), "public: blocks are not distinct")
    spends = [r for r in pub if r["kind"] == "spend" and not r["note"] and int(r["inputs"]) < 20]
    need(d20[0] < 0 and d20[1] == d20[0] * MIN_FEE_A, f"public against lab, 20 inputs: {d20}")
    lines.append(f"- The TSV records {len(pub)} transactions in {len(blocks)} distinct blocks. {WORDS[issuers['69']].capitalize()} blocks carry tag 69 and "
                 f"{WORDS[issuers['67']]} carry tag 67 (`measurements/public-transactions.tsv`).")
    lines.append(f"- Each of the {len(spends)} enterprise-address spends of 1, 2 or 5 inputs is {db} bytes and {df} lovelace above the lab transaction of the same scheme, "
                 f"variant and input count: the validity end is a larger slot number and takes {pub_w} bytes, not {lab_w}. "
                 f"The 20-input public spend was {-d20[0]} bytes smaller and cost {-d20[1]} lovelace less.")
    lines.append(f"- `transactions/public-*.cbor` are {checked} of the spends as submitted. For each scheme, the three published spends reference outputs 0-7 of its "
                 f"`fund-A2` transaction. Their revealed scripts match children 0-7.")
    reg, spend = by["stakereg-perchild"], by["A2-v44-stake-2in"]
    need(int(reg["slot"]) < int(spend["slot"]) and int(reg["script_bytes"]) == 2 * 71, "public stake: order or scripts")
    lines.append(f"- Stake: two per-child salted stake credentials were registered and delegated in one transaction ({n(reg['tx_bytes'])} B, "
                 f"fee {n(reg['fee'])}, deposits {n(2 * KEY_DEPOSIT)}, slot {reg['slot']}); the base-address spend of the two children followed it "
                 f"(slot {spend['slot']}).")
    return pub, lines


def public_table(pub):
    out = ["| Scheme | Funds at | Inputs | Bytes | Fee | Slot | Block | Tag | Transaction |", "|---|---|---:|---:|---:|---:|---:|---:|---|"]
    name, label = dict(SCHEMES), dict(VARIANTS)
    for r in pub:
        if r["kind"] == "spend":
            what = label[r["variant"]] + (", base address" if r["note"] else "")
            out.append(f"| {name[r['scheme']]} | {what} | {r['inputs']} | {n(r['tx_bytes'])} | {n(r['fee'])} | {r['slot']} | {r['block']} | {r['issuer_tag']} | `{r['txid'][:16]}…` |")
    return out


def totals(rows, refusals, tips):
    inb = [r for r in rows if r["result"] == "in a block"]
    by = {f: sum(r["forged_by"] == f for r in inb) for f in ("Dingo", "Scarab")}
    for run in ("s1", "s2"):
        need(len({(t["blocks"], t["tip_slot"], t["tip_hash"]) for t in tips if t["run"] == run}) == 1, f"{run}: the five nodes' tips differ")
    need(all(r["scarab"] == r["dingo"] == "refused" for r in refusals), "a refusal is not by both")
    need(all(r["same_bytes_to_both"] == "yes" for r in refusals), "a refused case did not use identical bytes")
    blocks = " and ".join(next(t["blocks"] for t in tips if t["run"] == run) for run in ("s1", "s2"))
    return [f"- The published TSV lists {len(inb)} transactions found on all five nodes; {by['Dingo']} in blocks forged by Dingo, {by['Scarab']} by Scarab "
            f"(`measurements/lab-transactions.tsv`).",
            f"- Both implementations refused {len(refusals)} test cases, each offered to both with identical bytes (`measurements/lab-refusals.tsv`).",
            f"- All five nodes reported the same final tip hash and block count in each run ({blocks}) (`measurements/lab-final-tips.tsv`)."]


def main():
    rows, refusals, tips = tsv("lab-transactions.tsv"), tsv("lab-refusals.tsv"), tsv("lab-final-tips.tsv")
    for p in sorted((D / "vectors").glob("*.json")):
        need(derive.check(p), f"{p.name}: vector differs")
    check_rows(rows)
    stray = [r for r in rows if r["note"] == "second, unneeded witness"]
    need(len(stray) == 2 and all(r["witnesses"] == "2" and r["result"] == "in a block" for r in stray), "unneeded-witness spends")
    blocks = {"totals": totals(rows, refusals, tips), "spends": spend_table(rows), "fees": fee_statement(rows), "curve": curve_table(rows),
              "growth": growth(rows), "stake": stake_table(rows), "bytes": byte_statements(rows)}
    pub, blocks["public"] = public(rows)
    blocks["publictable"] = public_table(pub)
    if "--markdown" in sys.argv:
        for name, lines in blocks.items():
            print(f"<!-- {name} -->\n" + "\n".join(lines) + "\n")
    else:
        readme = (D / "README.md").read_text().splitlines()
        for name, lines in blocks.items():
            for line in lines:
                need(line in readme, f"README lacks this {name} line: {line[:90]}")
        need(len(readme) < 200, f"README has {len(readme)} lines")
    for e in errors:
        print("DIFFERENCE:", e)
    print("ok" if not errors else f"{len(errors)} differences")
    sys.exit(1 if errors else 0)


if __name__ == "__main__":
    main()
