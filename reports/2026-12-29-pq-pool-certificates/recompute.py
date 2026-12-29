#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Recompute rewards.tsv and boundaries.tsv from measurements/epoch-reads.tsv, measurements/blocks.tsv and steps.tsv.

  python3 recompute.py          print both tables
  python3 recompute.py --check  compare them with the published files; exit status 1 on any difference
  python3 recompute.py --write  write them

Only the Dingo relay's reads are used; the other four nodes' rows in epoch-reads.tsv carry the same values.
For the boundary into epoch e (the reward update made in e-1 over the blocks and fees of e-2):
  deltaR1 = floor(min(1, blocks / 60) * rho * reserves), deltaT1 = floor(tau * (fees + deltaR1)), pot = fees + deltaR1 - deltaT1;
  each pool's reward f = floor(blocks_pool / blocks * go_total / go_pool * maxPool(pot, go_pool / total, pledge / total)),
  total = maxLovelaceSupply - reserves, with the pledge, owners and reward account current in epoch e - 4 (the go
  snapshot's); f is computed as if the pledge were met.
  treasury_residual = treasury change - deltaT1; reserves_residual = reserves change + deltaR1 - pot + sum of f.
went_to names the account whose balance rose by exactly f across the boundary, or the treasury if its residual is f.
"""
import csv
import sys
from fractions import Fraction
from math import floor
from pathlib import Path

HERE = Path(__file__).resolve().parent
# the networks' genesis (shelley-genesis.json; maxPledgeLeverage null in dijkstra-genesis.json)
RHO, TAU, A0, NOPT = Fraction(3, 1000), Fraction(1, 5), Fraction(3, 10), 2
ACTIVE_SLOTS, EPOCH, MAX_SUPPLY = Fraction(1, 10), 600, 2_000_000_000_000
POOLS = ("pool1", "pool2", "pool3")
KEYS = ("st1", "b1", "st2", "ra2", "b2", "st3", "o2")


def table(path):
    with open(path) as f:
        return list(csv.DictReader((l for l in f if not l.startswith("#")), delimiter="\t"))


def max_pool(pot, sigma, pledge):
    z0 = Fraction(1, NOPT)
    s, p = min(sigma, z0), min(pledge, z0)
    return floor(Fraction(pot) / (1 + A0) * (s + p * A0 * ((s - p * (z0 - s) / z0) / z0)))


def compute():
    fee = {r["txid"]: int(r["fee_lovelace"]) for r in table(HERE / "steps.tsv")}
    reads = [r for r in table(HERE / "measurements" / "epoch-reads.tsv") if r["node"] == "Dingo relay"]
    blocks = table(HERE / "measurements" / "blocks.tsv")
    rewards, boundaries = [], []
    for net in sorted({r["network"] for r in reads}):
        rd = {int(r["epoch"]): r for r in reads if r["network"] == net}
        made, fees = {}, {}
        for b in (b for b in blocks if b["network"] == net):
            e = int(b["epoch"])
            made[(e, b["issuer"])] = made.get((e, b["issuer"]), 0) + 1
            made[e] = made.get(e, 0) + 1
            for t in ([] if b["tx_ids"] == "-" else b["tx_ids"].split(",")):
                fees[e] = fees.get(e, 0) + fee[t]  # a KeyError here would be a transaction not in steps.tsv
        for e in sorted(rd):
            if e - 1 not in rd:
                continue
            a, b, be = rd[e - 1], rd[e], e - 2
            nb, nf = (made.get(be, 0), fees.get(be, 0)) if be >= 0 else (0, 0)
            reserves = int(a["reserves"])
            dr1 = floor(min(Fraction(1), Fraction(nb) / floor(ACTIVE_SLOTS * EPOCH)) * RHO * reserves)
            dt1 = floor(TAU * (nf + dr1))
            pot = nf + dr1 - dt1
            dtr = int(b["treasury"]) - int(a["treasury"])
            dres = int(b["reserves"]) - reserves
            delta = {k: int(b[f"{k}_reward"]) - int(a[f"{k}_reward"]) for k in KEYS
                     if a[f"{k}_reward"] != "unreg" and b[f"{k}_reward"] != "unreg"}
            fsum = 0
            if e >= 2:
                total = MAX_SUPPLY - reserves
                params = rd[max(e - 4, 0)]
                for p in POOLS:
                    go, go_total = int(a[f"{p}_go_stake"]), int(a["go_total_stake"])
                    n = made.get((be, p), 0)
                    pledge = int(params[f"{p}_pledge"])
                    f = floor(Fraction(n, nb) / Fraction(go, go_total) *
                              max_pool(pot, Fraction(go, total), Fraction(pledge, total))) if n else 0
                    fsum += f
                    got = [k for k, d in delta.items() if f > 0 and d == f]
                    if f > 0 and dtr - dt1 == f:
                        got.append("treasury")
                    rewards.append([net, e, be, p, n, nb, go, go_total, pot, params[f"{p}_reward_account"],
                                    params[f"{p}_owners"], pledge, f, ",".join(got) or ("none" if f > 0 else "-")])
            boundaries.append([net, e, be if be >= 0 else "-", nb, nf, reserves, dr1, dt1, dtr, dtr - dt1, pot,
                               fsum if e >= 2 else "-", dres, dres + dr1 - pot + fsum if e >= 2 else "-"])
    return rewards, boundaries


HEADERS = {
    "rewards.tsv": (
        "# Per network, boundary and pool (computed by recompute.py from the published reads and chain; went_to: inferred\n"
        "# from the measured balance changes). reward_account, owners and pledge are those current in\n"
        "# boundary_into_epoch - 4, the go snapshot's.\n",
        ["network", "boundary_into_epoch", "blocks_of_epoch", "pool", "pool_blocks", "all_blocks", "go_stake", "go_total",
         "reward_pot", "reward_account", "owners", "pledge", "f_computed", "went_to"]),
    "boundaries.tsv": (
        "# Per network and boundary (computed by recompute.py from the published reads and chain). treasury_residual =\n"
        "# treasury_delta - deltaT1, what the treasury received besides its ordinary growth; reserves_residual = reserves_delta +\n"
        "# deltaR1 - reward_pot + sum_f, the pool rewards computed but paid to no one.\n",
        ["network", "boundary_into_epoch", "blocks_of_epoch", "all_blocks", "fees", "reserves_before", "deltaR1", "deltaT1",
         "treasury_delta", "treasury_residual", "reward_pot", "sum_f", "reserves_delta", "reserves_residual"]),
}


def render(name, rows):
    comment, hdr = HEADERS[name]
    return comment + "\t".join(hdr) + "\n" + "".join("\t".join(str(x) for x in r) + "\n" for r in rows)


def main():
    rewards, boundaries = compute()
    out = {"rewards.tsv": render("rewards.tsv", rewards), "boundaries.tsv": render("boundaries.tsv", boundaries)}
    if "--write" in sys.argv[1:]:
        for name, text in out.items():
            (HERE / name).write_text(text)
    elif "--check" in sys.argv[1:]:
        bad = [name for name, text in out.items() if (HERE / name).read_text() != text]
        print("differs: " + ", ".join(bad) if bad else "rewards.tsv and boundaries.tsv reproduced")
        sys.exit(1 if bad else 0)
    else:
        sys.stdout.write(out["rewards.tsv"] + "\n" + out["boundaries.tsv"])


if __name__ == "__main__":
    main()
