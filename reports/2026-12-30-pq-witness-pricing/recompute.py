#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Recomputes this report's tables from its published files. Python 3.10+, standard library only.

  python3 recompute.py           recompute, print the tables, and compare them with the published TSVs and the README's tables
                                 (exit 1 on a difference)
  python3 recompute.py --markdown  print the README's tables
  python3 recompute.py --write   recompute and (re)write timing-summary.tsv, witness-fees.tsv, joined.tsv, in-script-join.tsv and
                                 hardware-summary.tsv

Inputs, all in this directory:
  measurements/timing-samples.tsv    every timed sample: machine, implementation, process, round, scheme, mode, calls, ns
  measurements/public-transactions.tsv and transactions/*.cbor
                                     the quantum-dingo transactions; their witness and size figures are read again from the CBOR
  measurements/lab-transactions.tsv  the local network's transactions (their fees are checked to be the minimum)
  measurements/in-script.tsv         used and declared units, reference-script bytes, size and fee of three script spends,
                                     as earlier reports published them
  measurements/hardware-processes.tsv  the other machines' and the GitHub runners' processes: platform, job, variant, implementation,
                                     process, scheme, mode, samples and the median per-call time of the samples, in ns to 0.001
                                     (the first step of the timing rule, taken before publishing; those samples are not published)
  measurements/hardware-jobs.tsv     each job's machine as the job saw it
  README.md                          its tables are checked against the values computed here

Rules:
  - a process's time for (scheme, mode) is the median of its samples' per-call times (ns / calls);
  - a scheme's time is the median over processes, with the least and greatest process; its ratio to Ed25519 is taken per
    process, over that process's own Ed25519 (the implementation's witness verifier), then the median and range of those;
  - medians of an even count are the mean of the two middle values (statistics.median);
  - hardware: a job's time and ratio are the median over its processes, as above; a row (one machine, or one runner label and
    processor model) gives the median over its jobs, with the least and greatest job; A's and B's first runs are job 1, from
    timing-samples.tsv; variant sha-off is the Go harness with Go's SHA-256 instructions turned off (GODEBUG), apart from the rest,
    and its table compares it with the default only over the jobs that ran both;
  - a witness's bytes are its [key object, signature object] item as encoded in the witness set; its fee is minFeeA times
    those bytes; Ed25519's is computed for a 32-byte key and a 64-byte signature (1 + 2 + 32 + 2 + 64 = 101 bytes);
  - lovelace per microsecond = witness fee / the scheme's verify time; relative to Ed25519 = (fee / Ed25519's fee) divided
    by the median in-process ratio;
  - the script comparator: priceSteps = 721/10,000,000 lovelace a step; at the cost model's notional picosecond per step,
    10^6 steps are one microsecond, so 72.1 lovelace; times_script_step_price = lovelace per microsecond / 72.1;
  - an in-script spend's execution fee is priced at the units it used, and its notional microseconds are its steps / 10^6;
    the spends paid for their declared units, ceiling(priceMem x mem + priceSteps x steps), and the rest of each fee is the
    linear fee, 15 lovelace a reference-script byte and the builder's margin;
  - every figure is computed from the raw rows and rounded once, where it is written.
"""
import csv
import math
import statistics as st
import sys
from fractions import Fraction
from pathlib import Path

D = Path(__file__).resolve().parent
M = D / "measurements"
PRICE_STEPS = Fraction(721, 10_000_000)
PRICE_MEM = Fraction(577, 10_000)
REF_SCRIPT_PER_BYTE = 15
SCHEMES = ["ed25519", "mldsa44", "mldsa65", "mldsa87", "slhdsa128s", "fndsa512"]
NAMES = {"ed25519": "Ed25519", "ed25519-go": "Ed25519, Go's crypto/ed25519", "mldsa44": "ML-DSA-44", "mldsa65": "ML-DSA-65",
         "mldsa87": "ML-DSA-87", "slhdsa128s": "SLH-DSA-SHA2-128s", "fndsa512": "FN-DSA-512"}
SCRIPT_SPENDS = {"slhdsa128s": "SLH-DSA-SHA2-128s, IOG's vault script in the transaction",
                 "mldsa44": "ML-DSA-44, split vault spend after the key's registration", "fndsa512": "FN-DSA-512 vault spend, script by reference"}
PUBLIC_STEPS = {"pp-fund": "1. the wallet pays 5 ada to each of the five keys", "pp-pay-mldsa44": "2. the ML-DSA-44 key pays 2 ada to the wallet",
                "pp-pay-mldsa65": "3. the ML-DSA-65 key pays 2 ada to the wallet", "pp-pay-mldsa87": "4. the ML-DSA-87 key pays 2 ada to the wallet",
                "pp-pay-slhdsa": "5. the SLH-DSA-SHA2-128s key pays 2 ada to the wallet", "pp-pay-fndsa": "6. the FN-DSA-512 key pays 2 ada to the wallet"}
ALG_IDS = {0x0001: "mldsa44", 0x0002: "mldsa65", 0x0003: "mldsa87", 0x0004: "slhdsa128s", 0xF001: "fndsa512"}


def read_tsv(path):
    with open(path, newline="") as f:
        return list(csv.DictReader(f, delimiter="\t"))


def write_tsv(path, rows, cols):
    with open(path, "w", newline="") as f:
        w = csv.writer(f, delimiter="\t", lineterminator="\n")
        w.writerow(cols)
        for r in rows:
            w.writerow([r[c] for c in cols])


# ---- CBOR, just enough to measure a transaction: definite lengths, as these transactions are written

def head(b, i):
    ai, mt = b[i] & 31, b[i] >> 5
    if ai < 24:
        return mt, ai, i + 1
    if ai > 27:
        raise ValueError("indefinite or reserved length")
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
    """the spans of an array's (or a map's keys and values in turn) items"""
    mt, v, j = head(b, i)
    out = []
    for _ in range(v * (2 if mt == 5 else 1)):
        k = end(b, j)
        out.append((j, k))
        j = k
    return out


def measure(tx):
    """sizeTxF, the fee, and each vkey witness: (scheme, encoded bytes, key object bytes, signature object bytes)"""
    top = items(tx, 0)
    if end(tx, 0) != len(tx) or len(top) not in (3, 4):
        raise ValueError("not a transaction")
    body, wits, aux = top[0], top[1], top[-1]
    size = 1 + (body[1] - body[0]) + (wits[1] - wits[0]) + (aux[1] - aux[0])
    fee = None
    kv = items(tx, body[0])
    for k in range(0, len(kv), 2):
        mt, key, _ = head(tx, kv[k][0])
        if mt == 0 and key == 2:
            fee = head(tx, kv[k + 1][0])[1]
    out = []
    kv = items(tx, wits[0])
    for k in range(0, len(kv), 2):
        if head(tx, kv[k][0])[1] != 0:
            continue
        i = kv[k + 1][0]
        mt, tag, j = head(tx, i)
        if mt == 6:
            i = j
        for s, e in items(tx, i):
            (ks, ke), (ss, se) = items(tx, s)
            _, kn, kb = head(tx, ks)
            _, sn, sb = head(tx, ss)
            alg = ALG_IDS[int.from_bytes(tx[kb + 1:kb + 3], "big")]
            out.append((alg, e - s, kn, sn))
    return size, fee, out


# ---- the tables. Every figure is computed from the raw rows and rounded once, where it is written.

def timing():
    per = {}
    for r in read_tsv(M / "timing-samples.tsv"):
        key = (r["machine"], r["implementation"], r["process"], r["scheme"], r["mode"])
        per.setdefault(key, []).append(int(r["ns"]) / int(r["calls"]) / 1000)
    pm = {k: st.median(v) for k, v in per.items()}
    rows = []
    for (mach, impl, mode) in sorted({(k[0], k[1], k[4]) for k in pm}):
        procs = sorted({k[2] for k in pm if k[:2] == (mach, impl)}, key=int)
        for s in [x for x in ["ed25519", "ed25519-go"] + SCHEMES[1:] if (mach, impl, procs[0], x, mode) in pm]:
            t = [pm[(mach, impl, p, s, mode)] for p in procs]
            q = [pm[(mach, impl, p, s, mode)] / pm[(mach, impl, p, "ed25519", mode)] for p in procs]
            n = sum(len(per[(mach, impl, p, s, mode)]) for p in procs)
            rows.append(dict(machine=mach, implementation=impl, mode=mode, scheme=s, processes=len(procs), samples=n,
                             median_us=st.median(t), least_us=min(t), greatest_us=max(t),
                             ratio_to_ed25519=st.median(q), ratio_least=min(q), ratio_greatest=max(q)))
    return rows


def timing_tsv(rows):
    f = {"median_us": "{:.2f}", "least_us": "{:.2f}", "greatest_us": "{:.2f}", "ratio_to_ed25519": "{:.3f}", "ratio_least": "{:.3f}",
         "ratio_greatest": "{:.3f}"}
    return [{k: f[k].format(v) if k in f else v for k, v in r.items()} for r in rows]


def witness_fees():
    pub = read_tsv(M / "public-transactions.tsv")
    rows, a_fee = [], None
    for r in pub:
        size, fee, ws = measure((D / "transactions" / f"{r['step']}.cbor").read_bytes())
        if (size, fee) != (int(r["size"]), int(r["fee"])) or len(ws) != 1:
            raise SystemExit(f"{r['step']}: the CBOR gives size {size}, fee {fee}, {len(ws)} witnesses; the TSV {r['size']}, {r['fee']}")
        alg, wb, kn, sn = ws[0]
        if (alg, wb) != (r["witness_scheme"], int(r["witness_bytes"])):
            raise SystemExit(f"{r['step']}: the CBOR gives a {alg} witness of {wb} B; the TSV {r['witness_scheme']} {r['witness_bytes']}")
        a, b = int(r["min_fee_a"]), int(r["min_fee_b"])
        if fee != a * size + b:
            raise SystemExit(f"{r['step']}: fee {fee} is not {a} x {size} + {b}")
        a_fee = a if a_fee is None else a_fee
        if r["step"].startswith("pp-pay-"):
            rows.append(dict(scheme=alg, source=r["txid"], key_object=kn, signature_object=sn, witness_bytes=wb,
                             min_fee_a=a, witness_fee=a * wb, tx_size=size, tx_fee=fee, tx_without_witness=size - wb))
    rows.sort(key=lambda r: SCHEMES.index(r["scheme"]))
    ed = dict(scheme="ed25519", source="computed", key_object=32, signature_object=64, witness_bytes=1 + 2 + 32 + 2 + 64,
              min_fee_a=a_fee, witness_fee=a_fee * 101, tx_size="-", tx_fee="-", tx_without_witness="-")
    return [ed] + rows


def joined(tim, fees):
    f = {r["scheme"]: int(r["witness_fee"]) for r in fees}
    rows = []
    for t in tim:
        if t["mode"] != "verify" or t["scheme"] not in f:
            continue
        us, q, fee = t["median_us"], t["ratio_to_ed25519"], f[t["scheme"]]
        rows.append(dict(machine=t["machine"], implementation=t["implementation"], scheme=t["scheme"], verify_us=us, ratio_to_ed25519=q,
                         witness_fee=fee, lovelace_per_us=fee / us, relative_to_ed25519=fee / f["ed25519"] / q,
                         times_script_step_price=fee / us / float(PRICE_STEPS * 10**6)))
    return rows


def joined_tsv(rows):
    f = {"verify_us": "{:.2f}", "ratio_to_ed25519": "{:.3f}", "lovelace_per_us": "{:.0f}", "relative_to_ed25519": "{:.1f}",
         "times_script_step_price": "{:.1f}"}
    return [{k: f[k].format(v) if k in f else v for k, v in r.items()} for r in rows]


def exec_fee(mem, steps):
    return math.ceil(PRICE_MEM * mem + PRICE_STEPS * steps)


def in_script(min_fee_a, min_fee_b):
    rows = []
    for r in read_tsv(M / "in-script.tsv"):
        mem, steps, size, fee = int(r["mem"]), int(r["steps"]), int(r["tx_size"]), int(r["tx_fee"])
        used = PRICE_STEPS * steps + PRICE_MEM * mem
        declared = exec_fee(int(r["declared_mem"]), int(r["declared_steps"]))
        linear, ref = min_fee_a * size + min_fee_b, REF_SCRIPT_PER_BYTE * int(r["reference_script_bytes"])
        rows.append(dict(scheme=r["scheme"], report=r["report"], mem=mem, steps=steps, notional_us=f"{steps / 1e6:.1f}",
                         step_fee=f"{float(PRICE_STEPS * steps):.0f}", memory_fee=f"{float(PRICE_MEM * mem):.0f}",
                         execution_lovelace_per_notional_us=f"{float(used / steps * 10**6):.1f}",
                         declared_execution_fee=declared, declared_over_used=f"{float(declared / used - 1) * 100:.2f}%",
                         linear_fee=linear, reference_script_fee=ref, remainder=fee - linear - declared - ref, tx_size=size, tx_fee=fee))
    return rows


# ---- hardware dependence

PLATFORMS = ["A", "B", "C", "D", "ubuntu-24.04", "ubuntu-24.04-arm", "macos-15", "windows-2025"]


def process_medians():
    """(platform, job, variant, implementation, process, scheme, mode) -> µs"""
    per = {}
    for r in read_tsv(M / "timing-samples.tsv"):
        key = (r["machine"], "1", "default", r["implementation"], r["process"], r["scheme"], r["mode"])
        per.setdefault(key, []).append(int(r["ns"]) / int(r["calls"]) / 1000)
    pm = {k: st.median(v) for k, v in per.items()}
    for r in read_tsv(M / "hardware-processes.tsv"):
        key = (r["platform"], r["job"], r["variant"], r["implementation"], r["process"], r["scheme"], r["mode"])
        if key in pm:
            raise SystemExit(f"process {key} twice")
        pm[key] = float(r["median_ns_per_call"]) / 1000
    return pm


def hardware_jobs():
    return {(r["platform"], r["job"]): r for r in read_tsv(M / "hardware-jobs.tsv")}


def job_medians():
    """(platform, job, variant, implementation, mode, scheme) -> (median over the job's processes, median ratio, processes)"""
    pm, jobs = process_medians(), hardware_jobs()
    per_job = {}
    for (plat, job, var, impl, mode) in sorted({(k[0], k[1], k[2], k[3], k[6]) for k in pm}):
        procs = sorted({k[4] for k in pm if (k[0], k[1], k[2], k[3], k[6]) == (plat, job, var, impl, mode)}, key=int)
        for s in ["ed25519", "ed25519-go"] + SCHEMES[1:]:
            if (plat, job, var, impl, procs[0], s, mode) not in pm:
                continue
            t = [pm[(plat, job, var, impl, p, s, mode)] for p in procs]
            q = [pm[(plat, job, var, impl, p, s, mode)] / pm[(plat, job, var, impl, p, "ed25519", mode)] for p in procs]
            per_job[(plat, job, var, impl, mode, s)] = (st.median(t), st.median(q), len(procs))
    if {(k[0], k[1]) for k in per_job} != set(jobs):
        raise SystemExit("hardware-jobs.tsv and the processes name different jobs")
    return per_job


def groups_of(jobs):
    return sorted({(p, jobs[(p, j)]["cpu"]) for (p, j) in jobs}, key=lambda g: (PLATFORMS.index(g[0]), g[1]))


def hardware(fees):
    jobs, per_job = hardware_jobs(), job_medians()
    fee = {r["scheme"]: int(r["witness_fee"]) for r in fees}
    rows = []
    for plat, cpu in groups_of(jobs):
        js = sorted((j for (p, j) in jobs if p == plat and jobs[(p, j)]["cpu"] == cpu), key=int)
        for var, impl, mode, s in sorted({k[2:] for k in per_job if k[0] == plat and k[1] in js}):
            got = [per_job[(plat, j, var, impl, mode, s)] for j in js if (plat, j, var, impl, mode, s) in per_job]
            t, q = [g[0] for g in got], [g[1] for g in got]
            us = st.median(t)
            rows.append(dict(platform=plat, cpu=cpu, implementation=impl, variant=var, mode=mode, scheme=s, jobs=len(got),
                             processes=sum(g[2] for g in got), median_us=us, least_us=min(t), greatest_us=max(t),
                             ratio_to_ed25519=st.median(q), ratio_least=min(q), ratio_greatest=max(q),
                             lovelace_per_us=fee[s] / us if s in fee else None))
    return rows


def hardware_tsv(rows):
    f = {"median_us": "{:.2f}", "least_us": "{:.2f}", "greatest_us": "{:.2f}", "ratio_to_ed25519": "{:.3f}", "ratio_least": "{:.3f}",
         "ratio_greatest": "{:.3f}", "lovelace_per_us": "{:.0f}"}
    return [{k: ("-" if v is None else f[k].format(v)) if k in f else v for k, v in r.items()} for r in rows]


def who(plat, cpu):
    return f"{plat} | {cpu}"


def span(xs, fmt):
    lo, hi = fmt.format(min(xs)), fmt.format(max(xs))
    return lo if lo == hi else f"{lo}–{hi}"


def hardware_markdown(hw, fees):
    out = {}
    fee = {r["scheme"]: int(r["witness_fee"]) for r in fees}
    jobs = hardware_jobs()
    groups = []
    for r in hw:
        if (r["platform"], r["cpu"]) not in groups:
            groups.append((r["platform"], r["cpu"]))
    get = {(r["platform"], r["cpu"], r["implementation"], r["variant"], r["mode"], r["scheme"]): r for r in hw}
    lines = []
    for plat, cpu in groups:
        js = [j for k, j in jobs.items() if k[0] == plat and j["cpu"] == cpu]
        lo = [float(x) for j in js for x in j["load"].split("–") if x not in ("n/a", "")]
        if all(j["runner"] == "our machine" for j in js):
            load = "; ".join(span([float(x) for x in j["load"].split("–")], "{:.1f}") for j in sorted(js, key=lambda j: int(j["job"])))
        else:
            load = span(lo, "{:.1f}") if lo else "not read"
        sha = [(float(j["sha256_ns"]), float(j["sha256_ns_shaoff"])) for j in js if j["sha256_ns"]]
        shacell = f"{span([a for a, _ in sha], '{:.0f}')} ({span([b for _, b in sha], '{:.0f}')})" if sha else "not measured"
        n_go = get[(plat, cpu, "dingo", "default", "verify", "ed25519")]["processes"]
        n_jvm = get[(plat, cpu, "scarab", "default", "verify", "ed25519")]["processes"]
        lines.append(f"| {who(plat, cpu)} | {span([int(j['logical_cpus']) for j in js], '{}')} | {' / '.join(sorted({j['flags'] for j in js}))} | "
                     f"{' / '.join(sorted({j['os'] for j in js}))}; {' / '.join(sorted({j['virtualisation'] for j in js}))} | "
                     f"{len(js)}; {n_go} + {n_jvm} | {load} | {shacell} |")
    out["hardware platforms"] = lines
    for impl in ("dingo", "scarab"):
        lines = []
        for plat, cpu in groups:
            cells = []
            for s in SCHEMES:
                r = get[(plat, cpu, impl, "default", "verify", s)]
                spread = f" [{r['least_us']:.1f}–{r['greatest_us']:.1f}]" if r["jobs"] > 1 else ""
                cells.append(f"{r['median_us']:.1f}{spread}; {r['ratio_to_ed25519']:.2f}")
            lines.append(f"| {who(plat, cpu)} | {get[(plat, cpu, impl, 'default', 'verify', 'ed25519')]['jobs']} | " + " | ".join(cells) + " |")
        out[f"hardware {impl}"] = lines
    lines = []
    for plat, cpu in groups:
        cells = [" / ".join(f"{get[(plat, cpu, impl, 'default', 'verify', s)]['lovelace_per_us']:,.0f}" for impl in ("dingo", "scarab")) for s in SCHEMES]
        lines.append(f"| {who(plat, cpu)} | " + " | ".join(cells) + " |")
    out["hardware lovelace"] = lines
    lines = []
    for s in SCHEMES:
        cells = []
        for impl in ("dingo", "scarab"):
            rs = [r for r in hw if (r["implementation"], r["variant"], r["mode"], r["scheme"]) == (impl, "default", "verify", s)]
            cells += [span([r["median_us"] for r in rs], "{:.1f}"), span([r["ratio_to_ed25519"] for r in rs], "{:.2f}"),
                      span([r["lovelace_per_us"] for r in rs], "{:,.0f}"),
                      span([fee[s] / fee["ed25519"] / r["ratio_to_ed25519"] for r in rs], "{:.1f}")]
        lines.append(f"| {NAMES[s]} | " + " | ".join(cells) + " |")
    out["hardware ranges"] = lines
    lines = []
    for r in sha_toggle():
        lines.append(f"| {who(r['platform'], r['cpu'])} | {r['jobs']} | {r['sha']} | {r['on_us']:.1f} / {r['off_us']:.1f} | "
                     f"{r['off_us'] / r['on_us']:.2f} | {r['on_ratio']:.2f} / {r['off_ratio']:.2f} | {r['others'] * 100:.1f}% |")
    out["hardware sha-off"] = lines
    return out


def sha_toggle():
    """per platform and processor, over the jobs that ran Go both by default and with its SHA-256 instructions off: Dingo's
    SLH-DSA verify time and ratio to Ed25519 each way (medians over those jobs), the largest relative change of any other
    scheme's verify time, and the SHA-256 probe each way"""
    jobs, per_job = hardware_jobs(), job_medians()
    rows = []
    for plat, cpu in groups_of(jobs):
        js = sorted((j for (p, j) in jobs if p == plat and jobs[(p, j)]["cpu"] == cpu
                     and (p, j, "sha-off", "dingo", "verify", "slhdsa128s") in per_job), key=int)
        if not js:
            continue
        med = lambda var, s, i: st.median(per_job[(plat, j, var, "dingo", "verify", s)][i] for j in js)
        others = [abs(med("sha-off", s, 0) / med("default", s, 0) - 1) for s in ["ed25519", "ed25519-go"] + SCHEMES[1:] if s != "slhdsa128s"]
        probes = [jobs[(plat, j)] for j in js if jobs[(plat, j)]["sha256_ns"]]
        sha = (f"{st.median(float(j['sha256_ns']) for j in probes):.0f} / {st.median(float(j['sha256_ns_shaoff']) for j in probes):.0f}"
               if probes else "not measured")
        rows.append(dict(platform=plat, cpu=cpu, jobs=len(js), sha=sha, on_us=med("default", "slhdsa128s", 0),
                         off_us=med("sha-off", "slhdsa128s", 0), on_ratio=med("default", "slhdsa128s", 1),
                         off_ratio=med("sha-off", "slhdsa128s", 1), others=max(others)))
    return rows


def job_spreads(hw):
    """the largest (greatest job / least job - 1) on one processor model, and per runner label across its jobs, verify mode"""
    one = {}
    for r in hw:
        if r["variant"] == "default" and r["mode"] == "verify" and r["jobs"] > 1 and r["scheme"] in SCHEMES:
            v = r["greatest_us"] / r["least_us"] - 1
            k = (r["platform"], r["cpu"], r["implementation"])
            if v > one.get(k, (-1,))[0]:
                one[k] = (v, r["scheme"])
    pm, jobs = process_medians(), hardware_jobs()
    label = {}
    for plat in {p for p, _ in jobs}:
        js = [j for p, j in jobs if p == plat]
        if len({jobs[(plat, j)]["cpu"] for j in js}) < 2:
            continue
        for impl in ("dingo", "scarab"):
            for s in SCHEMES:
                t = []
                for j in js:
                    procs = sorted({k[4] for k in pm if k[:4] == (plat, j, "default", impl) and k[5:] == (s, "verify")})
                    t.append(st.median(pm[(plat, j, "default", impl, p, s, "verify")] for p in procs))
                label[(plat, impl, s)] = (min(t), max(t))
    return one, label


# ---- the README's tables, from the same values

def c(x):
    return f"{int(x):,}"


def markdown(tim, fees, join, scr):
    out = {}
    jd = {(r["machine"], r["implementation"], r["scheme"]): r for r in join}
    fd = {r["scheme"]: r for r in fees}
    lines = []
    for s in SCHEMES:
        d, k, f = jd[("A", "dingo", s)], jd[("A", "scarab", s)], fd[s]
        cell = lambda r: f"{r['verify_us']:.1f} ({r['ratio_to_ed25519']:.2f}) | {r['lovelace_per_us']:,.0f} ({r['relative_to_ed25519']:.1f})"
        wb = c(f["witness_bytes"]) + (" (computed)" if s == "ed25519" else "")
        lines.append(f"| {NAMES[s]} | {wb} | {c(f['witness_fee'])} | {cell(d)} | {cell(k)} |")
    out["summary"] = lines
    for mach in ("A", "B"):
        lines = []
        for s in ["ed25519", "ed25519-go"] + SCHEMES[1:]:
            cells = []
            for impl in ("dingo", "scarab"):
                for mode in ("verify", "witness"):
                    r = [t for t in tim if (t["machine"], t["implementation"], t["mode"], t["scheme"]) == (mach, impl, mode, s)]
                    cells.append(f"{r[0]['median_us']:.1f} [{r[0]['least_us']:.1f}–{r[0]['greatest_us']:.1f}]; {r[0]['ratio_to_ed25519']:.3f}"
                                 if r else "")
            lines.append(f"| {NAMES[s]} | " + " | ".join(cells) + " |")
        out[f"timing {mach}"] = lines
    out["fees"] = [f"| {NAMES[r['scheme']]} | {c(r['key_object'])} | {c(r['signature_object'])} | {c(r['witness_bytes'])} | {c(r['witness_fee'])} | "
                   + ("none (computed)" if r["source"] == "computed" else f"{c(r['tx_size'])} B, {c(r['tx_fee'])}") + " |" for r in fees]
    out["in-script"] = [f"| {SCRIPT_SPENDS[r['scheme']]} ([{r['report'][:10]}](../{r['report']}/README.md)) | {c(r['mem'])} / {c(r['steps'])} | "
                        f"{float(r['notional_us']):,.1f} | {c(r['step_fee'])} + {c(r['memory_fee'])} | {r['execution_lovelace_per_notional_us']} | "
                        f"{c(r['declared_execution_fee'])} (+{float(r['declared_over_used'][:-1]):.0f}%) | {c(r['tx_size'])} B, {c(r['tx_fee'])} |"
                        for r in scr]
    pub = read_tsv(M / "public-transactions.tsv")
    out["public"] = [f"| {PUBLIC_STEPS[r['step']]} | `{r['txid']}` | {c(r['size'])} B | {c(r['fee'])} | {NAMES[r['witness_scheme']]}, "
                     f"{c(r['witness_bytes'])} B | {r['slot']} | {r['block_no']} | `{r['issuer_prefix']}…` ({r['issuer_tag']}) |" for r in pub]
    return out


def overheads(tim):
    """per machine and implementation, the largest witness-mode median over the verify-mode median, across schemes"""
    out = {}
    for t in tim:
        if t["mode"] == "witness":
            v = [u for u in tim if (u["machine"], u["implementation"], u["mode"], u["scheme"]) == (t["machine"], t["implementation"], "verify", t["scheme"])][0]
            k = (t["machine"], t["implementation"])
            out[k] = max(out.get(k, -1.0), t["median_us"] / v["median_us"] - 1)
    return out


def main():
    tim, fees = timing(), witness_fees()
    join = joined(tim, fees)
    pub = read_tsv(M / "public-transactions.tsv")
    scr = in_script(int(pub[0]["min_fee_a"]), int(pub[0]["min_fee_b"]))
    tt, jt = timing_tsv(tim), joined_tsv(join)
    tables = {"timing-summary.tsv": (tt, list(tt[0])), "witness-fees.tsv": (fees, list(fees[0])), "joined.tsv": (jt, list(jt[0])),
              "in-script-join.tsv": (scr, list(scr[0]))}
    lab = read_tsv(M / "lab-transactions.tsv")
    for r in lab:
        if int(r["fee"]) != int(r["min_fee_a"]) * int(r["size"]) + int(r["min_fee_b"]):
            raise SystemExit(f"lab {r['step']}: fee {r['fee']} is not the minimum")
    md = markdown(tim, fees, join, scr)
    hw = hardware(fees)
    md.update(hardware_markdown(hw, fees))
    ht = hardware_tsv(hw)
    tables["hardware-summary.tsv"] = (ht, list(ht[0]))
    if "--write" in sys.argv:
        for name, (rows, cols) in tables.items():
            write_tsv(D / name, rows, cols)
    if "--markdown" in sys.argv:
        for k, lines in md.items():
            print(f"== {k}")
            print("\n".join(lines))
        return
    bad = 0
    for name, (rows, cols) in tables.items():
        got = [{col: str(r[col]) for col in cols} for r in rows]
        if read_tsv(D / name) != got:
            print(f"DIFFERS: {name}")
            bad += 1
    readme = (D / "README.md").read_text().splitlines()
    for k, lines in md.items():
        missing = [l for l in lines if l not in readme]
        if missing:
            print(f"DIFFERS: README.md, {k} table, e.g. {missing[0]}")
            bad += 1
    print("Script CPU at quantum-dingo's priceSteps: %s lovelace per 10^9 steps; %s lovelace per notional microsecond (10^6 steps)"
          % (float(PRICE_STEPS * 10**9), float(PRICE_STEPS * 10**6)))
    ed_steps = 53_384_111 + 14_333 * 4
    print("verifyEd25519Signature on a 32-byte message: %d steps (%.2f notional us), %s lovelace for steps, %s for its 10 memory units"
          % (ed_steps, ed_steps / 1e6, float(PRICE_STEPS * ed_steps), float(PRICE_MEM * 10)))
    print("largest witness-mode over verify-mode median: " + ", ".join(f"{m} {i} {v * 100:.1f}%" for (m, i), v in sorted(overheads(tim).items())))
    one, label = job_spreads(hw)
    for r in sha_toggle():
        print(f"SHA-256 instructions off, {r['platform']}, {r['cpu']}, over {r['jobs']} job(s): Dingo SLH-DSA {r['on_us']:.2f} -> "
              f"{r['off_us']:.2f} us ({(r['off_us'] / r['on_us'] - 1) * 100:+.2f}%), other schemes at most {r['others'] * 100:.2f}%")
    print("largest spread between jobs on one processor model (verify), greatest job over least:")
    for (plat, cpu, impl), (v, w) in sorted(one.items()):
        print(f"  {plat}, {cpu}, {impl}: {v * 100:.1f}% ({w})")
    for (plat, impl, s), (lo, hi) in sorted(label.items()):
        print(f"  {plat} {impl} {s}: jobs {lo:.1f} to {hi:.1f} us, greatest/least {hi / lo:.2f}")
    for rows in (jt, scr):
        print()
        print("\t".join(rows[0]))
        for r in rows:
            print("\t".join(str(v) for v in r.values()))
    if bad:
        sys.exit(1)
    print("\nall tables match the published TSVs and the README")


if __name__ == "__main__":
    main()
