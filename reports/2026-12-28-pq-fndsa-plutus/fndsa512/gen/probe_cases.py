# SPDX-License-Identifier: Apache-2.0
"""Writes the inputs of the probe test build (verify.py probe, probe-nozero): cases whose HashToPoint
output is a chosen stream S, given to the probe as mask = S xor SHAKE256(nonce || mu).

A signature needing 10 or more HashToPoint blocks cannot be found by search (about 2^60 signing
attempts for 10). With a chosen S, c is chosen, and a key is built for it: s1 and s2 are taken
from a valid signature of cases/main.tsv, and h = (c - s1) / s2 (fndsa_ref.key_for), so the probe's
verification passes with that signature's norms. Kinds:

  min, max   S needs `blocks` blocks (8 to 15), with the fewest or the most rejected words that
             count allows; four cases each, from four source signatures
  s2zero     s2 = 0, and every other check passes: c is small, so s1 = c is in range and its norm
             is under the bound (the probe refuses it; probe-nozero accepts it)
  cap        15 blocks keep only 511 words: the probe refuses it (go-fn-dsa would read on)

    python3 -B -I gen/probe_cases.py CASES.tsv OUT.tsv      (CASES.tsv: cases/main.tsv)
"""
import csv
import hashlib
import os
import random
import sys

sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "ref"))
import fndsa_ref as F  # noqa: E402

Q, N, ACCEPT = F.Q, F.N, 5 * F.Q
WORDS = 68 * 15                    # the 15 blocks the probe's mask covers


def stream(r, cs, rejected_at):
    """Words: the kept ones carry cs (values in [0, q)) in order; the rejected ones are >= 5q."""
    out, it = [], iter(cs)
    for i in range(WORDS):
        out.append(r.randrange(ACCEPT, 1 << 16) if i in rejected_at else next(it) + Q * r.randrange(5))
    return b"".join(w.to_bytes(2, "little") for w in out)


def blocks_of(s):
    """(blocks, rejected words in them): the blocks HashToPoint squeezes from the stream s, and the
    rejected words the script counts in them (all of those blocks' words, as its compaction does);
    (None, rejected words in all 15) when 15 blocks keep fewer than 512."""
    ws = [int.from_bytes(s[k:k + 2], "little") for k in range(0, len(s), 2)]
    kept = 0
    for i, w in enumerate(ws):
        kept += w < ACCEPT
        if kept == N:
            b = (2 * i + 2 + 135) // 136
            return b, sum(1 for v in ws[:68 * b] if v >= ACCEPT)
    return None, sum(1 for v in ws if v >= ACCEPT)


def c_of(s):
    ws = (int.from_bytes(s[k:k + 2], "little") for k in range(0, len(s), 2))
    return [w % Q for w in ws if w < ACCEPT][:N]


def model(pk, msg, sig, s):
    """The Python model's verdict and reason for (pk, msg, sig) with the hash output s."""
    if blocks_of(s)[0] is None:
        return "n/a", "more than 15 blocks"
    h = F.modq_decode(pk[1:])
    s2 = F.comp_decode(sig[1 + F.NONCE:])
    if h is None or s2 is None:
        return "false", "encoding"
    s2h = F.intt([x * y % Q for x, y in zip(F.ntt([v % Q for v in s2]), h)])
    s1 = [F.centred((ci - ri) % Q) for ci, ri in zip(c_of(s), s2h)]
    n2 = sum(v * v for v in s2)
    if any(abs(v) > F.BINF for v in s1):
        return "false", "s1-range"
    if sum(v * v for v in s1) + n2 > F.BOUND:
        return "false", "norm"
    if n2 == 0:
        return "false", "s2-zero (every other check passes)"
    return "true", "ok"


def main():
    src, out = sys.argv[1], sys.argv[2]
    rows = []
    for x in csv.DictReader(open(src), delimiter="\t"):
        if x["class"] == "valid" and x["iface"] == "full" and len(x["msg"]) == 64:
            pk, sig = bytes.fromhex(x["pk"]), bytes.fromhex(x["sig"])
            s1, s2 = F.s1_of(pk, F.compute_mu(pk, F.PURE, bytes.fromhex(x["msg"])), sig)
            if F.key_for(s1, s2, [0] * N) is not None:     # s2 invertible: a key can be built for any c
                rows.append((pk, sig, s1, s2))
    r = random.Random("fndsa-plutus probe 2026-12-28")
    cases = []

    def add(cid, kind, pk, sig, s, expect):
        msg = hashlib.sha256(cid.encode()).digest()
        mu = F.compute_mu(pk, F.PURE, msg)
        mask = bytes(a ^ b for a, b in zip(s, F.shake(sig[1:1 + F.NONCE] + mu, len(s))))
        b, rej = blocks_of(s)
        py, why = model(pk, msg, sig, s)
        cases.append({"id": cid, "kind": kind, "blocks": b or ">15", "rejected": rej, "expect": expect,
                      "python": py, "python_why": why, "pk": pk.hex(), "msg": msg.hex(), "sig": sig.hex(),
                      "mask": mask.hex()})

    for blocks in range(8, 16):
        for kind in ("min", "max"):
            for rep in range(4):
                _, sig, s1, s2 = rows[(4 * (blocks - 8) + rep) % len(rows)]
                n = 68 * blocks
                if kind == "min":      # 511 kept in the first blocks - 1 blocks, the last block all kept
                    tot = max(0, n - 579)
                    pos = set(r.sample(range(n - 68), tot))
                else:                  # 512 kept in all, at most 67 rejected in the last block
                    tot = n - 512
                    while True:
                        pos = set(r.sample(range(n), tot))
                        if sum(1 for i in pos if i >= n - 68) <= 67:
                            break
                s = stream(r, [r.randrange(Q) for _ in range(WORDS)], pos)
                pk = F.key_for(s1, s2, c_of(s))
                assert blocks_of(s) == (blocks, tot), (blocks, kind, blocks_of(s))
                add(f"b{blocks}-{kind}-{rep}", kind, pk, sig, s, "unit")
    pk0, sig0 = rows[0][:2]
    small = [v % Q for v in (r.randrange(-200, 201) for _ in range(WORDS))]
    zero = sig0[:1 + F.NONCE] + F.comp_encode([0] * N)
    add("s2zero", "s2zero", pk0, zero, stream(r, small, set()), "error")
    add("cap", "cap", pk0, sig0, stream(r, [r.randrange(Q) for _ in range(WORDS)], set(r.sample(range(WORDS), WORDS - 511))),
        "error")
    cols = ["id", "kind", "blocks", "rejected", "expect", "python", "python_why", "pk", "msg", "sig", "mask"]
    with open(out, "w", encoding="ascii") as f:
        f.write("\t".join(cols) + "\n")
        for c in cases:
            f.write("\t".join(str(c[k]) for k in cols) + "\n")
    print(len(cases), "cases")


if __name__ == "__main__":
    main()
