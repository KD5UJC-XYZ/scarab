#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Recompute measurements/windows.tsv from measurements/blocks.tsv and measurements/window-bounds.tsv.

Read-only: writes the table to standard output and changes no file. Usage, from this directory:

    python3 aggregate.py | diff - measurements/windows.tsv

- A block belongs to a window when its slot's start time t satisfies start <= t < end (half-open intervals, the
  bounds of window-bounds.tsv). The script checks that this gives the window column of blocks.tsv.
- Rates divide by the unrounded elapsed seconds, end - start.
- Quantiles: sort the values and take the value at the zero-based index round(p * (N - 1)), with Python's round
  (halves to even).
- Inputs count all inputs of the window's blocks that hold one of its transactions.
"""
import csv
import sys
from collections import Counter
from datetime import datetime
from pathlib import Path

HERE = Path(__file__).resolve().parent
NODES = ["relay", "pool1", "pool2", "scarab", "scarab2"]


def when(text):
    return datetime.fromisoformat(text.replace("Z", "+00:00"))


def rows(name):
    with open(HERE / "measurements" / name, newline="") as f:
        return list(csv.DictReader(f, delimiter="\t"))


def quantiles(values):
    if not values:
        return "-"
    v = sorted(values)

    def q(p):
        return v[min(len(v) - 1, int(round(p * (len(v) - 1))))]

    return f"n={len(v)} p50={q(0.5):.2f} p90={q(0.9):.2f} max={v[-1]:.2f}"


def mean(values):
    return sum(values) / len(values) if values else 0.0


def main():
    blocks = rows("blocks.tsv")
    bounds = rows("window-bounds.tsv")
    for b in blocks:
        t = when(b["slot_time"])
        inside = [w["window"] for w in bounds if when(w["start"]) <= t < when(w["end"])]
        expected = inside[0] if inside else "outside"
        if len(inside) > 1 or expected != b["window"]:
            sys.exit(f"block {b['hash']}: window {b['window']} in blocks.tsv, {inside or 'outside'} from the bounds")
    out = csv.writer(sys.stdout, delimiter="\t", lineterminator="\n")
    out.writerow(["window", "route", "start", "end", "seconds", "blocks", "blocks_by_impl", "route_txs", "route_inputs",
                  "txs_per_block_mean", "route_txs_per_s", "inputs_per_s", "body_pct_mean", "declared_mem_pct_mean",
                  "declared_steps_pct_mean"] + [f"adopt_{n}" for n in NODES])
    for w in bounds:
        bs = [b for b in blocks if b["window"] == w["window"]]
        seconds = (when(w["end"]) - when(w["start"])).total_seconds()
        route_txs = sum(int(b["route_txs"]) for b in bs)
        route_inputs = sum(int(b["inputs"]) for b in bs if int(b["route_txs"]))
        by_impl = Counter(b["issuer_impl"] for b in bs)
        adoption = {n: [float(b[f"adopt_s_{n}"]) for b in bs if b[f"adopt_s_{n}"] not in ("", "-")] for n in NODES}
        out.writerow([w["window"], w["route"], w["start"], w["end"], f"{seconds:.6f}", len(bs),
                      ";".join(f"{k}={v}" for k, v in sorted(by_impl.items())), route_txs, route_inputs,
                      f"{mean([int(b['txs']) for b in bs]):.2f}", f"{route_txs / seconds:.4f}", f"{route_inputs / seconds:.2f}",
                      f"{mean([float(b['body_pct']) for b in bs]):.2f}", f"{mean([float(b['mem_pct']) for b in bs]):.2f}",
                      f"{mean([float(b['steps_pct']) for b in bs]):.2f}"] + [quantiles(adoption[n]) for n in NODES])


if __name__ == "__main__":
    main()
