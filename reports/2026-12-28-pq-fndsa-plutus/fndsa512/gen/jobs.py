# SPDX-License-Identifier: Apache-2.0
"""Jobs for the harness's batch command (columns id, expect, args; args b:HEX,... as Data bytestrings)
from the published cases. expect is unit when the case should verify, else error.

    python3 -B -I gen/jobs.py main CASES.tsv OUTDIR     OUTDIR/main-full.jobs, main-pfx.jobs, main-mu.jobs
                                                        (cases/main.tsv, per interface: full (pk, msg, sig);
                                                        pfx (pk, prefix, msg, sig), the bytes ComputeMu puts
                                                        between the hashed key and the message; mu (pk, mu, sig))
    python3 -B -I gen/jobs.py probe PROBE.tsv OUT        the probe build's (pk, msg, sig, mask) (cases/probe.tsv)
    python3 -B -I gen/jobs.py zero CASES.tsv OUT         the probe build's, with a zero mask, for the valid pure
                                                        cases with 32-byte messages: the probe's own overhead
    python3 -B -I gen/jobs.py spends SPENDS.tsv OUT      the full build's (pk, msg, sig) (cases/public-spends.tsv)
"""
import csv
import os
import sys

OID_SHA3_256 = bytes.fromhex("0609608648016503040208")
MASK = 136 * 15


def prefix(iface, ctx):
    """go-fn-dsa util.go ComputeMu: 00, len, ctx for a context; 01, len, ctx, the OID for a pre-hash."""
    if iface == "ctx":
        return bytes([0, len(ctx)]) + ctx
    if iface == "pre":
        return bytes([1, len(ctx)]) + ctx + OID_SHA3_256
    raise ValueError(iface)


def rows(path):
    return list(csv.DictReader(open(path, encoding="ascii"), delimiter="\t"))


def write(path, jobs):
    with open(path, "w", encoding="ascii") as f:
        f.write("id\texpect\targs\n")
        for i, e, args in jobs:
            f.write(f"{i}\t{e}\t{','.join('b:' + a for a in args)}\n")


def main():
    what, src, out = sys.argv[1:4]
    if what == "main":
        js = {"full": [], "pfx": [], "mu": []}
        for r in rows(src):
            e = "unit" if r["ref"] == "true" else "error"
            if r["iface"] in ("full", "mu"):
                js[r["iface"]].append((r["id"], e, [r["pk"], r["msg"], r["sig"]]))
            else:
                js["pfx"].append((r["id"], e, [r["pk"], prefix(r["iface"], bytes.fromhex(r["pfx"])).hex(), r["msg"], r["sig"]]))
        for v, j in js.items():
            write(os.path.join(out, f"main-{v}.jobs"), j)
    elif what == "probe":
        write(out, [(r["id"], r["expect"], [r["pk"], r["msg"], r["sig"], r["mask"]]) for r in rows(src)])
    elif what == "zero":
        write(out, [(r["id"], "unit", [r["pk"], r["msg"], r["sig"], "00" * MASK]) for r in rows(src)
                    if r["class"] == "valid" and r["iface"] == "full" and len(r["msg"]) == 64])
    elif what == "spends":
        write(out, [(r["id"], "unit", [r["pk"], r["msg"], r["sig"]]) for r in rows(src)])
    else:
        raise SystemExit(__doc__)


if __name__ == "__main__":
    main()
