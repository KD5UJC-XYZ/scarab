# SPDX-License-Identifier: Apache-2.0
"""Checks replay.sh's runs in OUT against the published measurements, and writes the probe tables.

  - the public spends' key, message and signature (OUT/public-spends.tsv), against cases/public-spends.tsv;
  - the 158 cases (cases/main.tsv): the verifier's verdicts and units on plutigo (OUT/main-*.out),
    go-fn-dsa's verdicts (OUT/main-go.tsv) and the Python model's, against measurements/offline-cases.tsv
    and against each case's expected verdict;
  - the probe build: OUT/probe-overhead.tsv, its cost over the verifier with a zero mask (constant per
    block count; a + b * blocks is the line through the two counts measured, 8 and 9);
    OUT/wrapper-overhead.tsv, the vault's cost over the bare verifier on the two public spends;
    OUT/blocks-probe.tsv, every probe case with its cost less the probe's overhead (the verifier's cost
    had SHAKE256 given that output) and that plus the wrapper's overhead on the public spends (a vault
    spend with one output). Each is compared with its copy in measurements/.

Every run must hold exactly the jobs it was given, once each (each main run the cases of its interface),
with the expected outcome given to it, and end in that outcome: unit or error, exactly, for the main and
probe cases; unit for the zero-mask and spend runs. The probe build without the s2 != 0 check is the one
exception: it must end in unit on s2zero, whose expected outcome is error, and in the expected outcome on
every other probe case. Any difference, missing or extra job, or other outcome exits 1.

    python3 -B -I gen/replay_check.py OUT
"""
import csv
import filecmp
import os
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
TOP = os.path.join(HERE, "..", "..")
sys.path.insert(0, os.path.join(HERE, "..", "ref"))
sys.path.insert(0, HERE)
import fndsa_ref as F  # noqa: E402
import jobs as J  # noqa: E402

MEM, STEPS = 16_500_000, 10_000_000_000


def rows(path):
    return list(csv.DictReader(open(path, encoding="ascii"), delimiter="\t"))


def rd(path, key="id"):
    rs = rows(path)
    m = {r[key]: r for r in rs}
    if len(m) != len(rs):
        raise SystemExit(f"{path}: a {key} appears more than once")
    return m


def outcomes(bad, what, run, want):
    """run: a batch output by id; want: id -> the outcome expected, unit or error. Checks the jobs' ids, the
    expected outcome each job was given, and the outcome it ended in."""
    if set(run) != set(want):
        bad.append((what, "jobs", sorted(set(run) ^ set(want))))
    for i in sorted(set(run) & set(want)):
        if (run[i]["expect"], run[i]["verdict"]) != (want[i], want[i]):
            bad.append((what, i, "expect", run[i]["expect"], "verdict", run[i]["verdict"], "want", want[i]))


def write(path, cols, rows):
    with open(path, "w", encoding="ascii") as f:
        f.write("\t".join(cols) + "\n")
        for r in rows:
            f.write("\t".join(str(r[c]) for c in cols) + "\n")


def model(r):
    pk, msg, sig = (bytes.fromhex(r[k]) for k in ("pk", "msg", "sig"))
    if r["iface"] == "mu":
        return F.verify_mu(pk, msg, sig) if len(msg) == 64 else False
    if len(pk) != F.KEY_SIZE or len(sig) != F.SIG_SIZE or pk[0] != 0x09 or sig[0] != 0x39:
        return False
    pfx = F.PURE if r["iface"] == "full" else J.prefix(r["iface"], bytes.fromhex(r["pfx"]))
    return F.verify(pk, msg, sig, pfx)


def main():
    out = sys.argv[1]
    bad = []
    cases = rd(os.path.join(TOP, "cases", "main.tsv"))
    pub = rd(os.path.join(TOP, "measurements", "offline-cases.tsv"))
    if set(pub) != set(cases):
        bad.append(("case", "ids", sorted(set(pub) ^ set(cases))))
    run = {}
    build = {"full": "full", "ctx": "pfx", "pre": "pfx", "mu": "mu"}
    for v in ("full", "pfx", "mu"):
        r = rd(os.path.join(out, f"main-{v}.out"))
        own = {i for i, c in cases.items() if build.get(c["iface"]) == v}
        if set(r) != own:
            bad.append(("case", f"main-{v}.out jobs", sorted(set(r) ^ own)))
        if set(r) & set(run):
            bad.append(("case", "in two runs", sorted(set(r) & set(run))))
        run.update(r)
    outcomes(bad, "case", run, {i: "unit" if c["ref"] == "true" else "error" for i, c in cases.items()})
    go = rd(os.path.join(out, "main-go.tsv"))
    if set(go) != set(cases):
        bad.append(("case", "go ids", sorted(set(go) ^ set(cases))))
    for i in sorted(set(pub) & set(run) & set(go) & set(cases)):
        r, p, ref = run[i], pub[i], cases[i]["ref"]
        verdict = {"unit": "true", "error": "false"}.get(r["verdict"], r["verdict"])
        got = (verdict, r["cpu"], r["mem"], go[i]["expect"], go[i]["go"], "true" if model(cases[i]) else "false")
        want = (p["plutigo"], p["plutigo_cpu"], p["plutigo_mem"], ref, p["go_fn_dsa"], p["python"])
        if got != want or {p["plutigo"], p["go_fn_dsa"], p["python"]} != {ref}:
            bad.append(("case", i, got, want, ref))
    print(f"cases: {len(pub)} replayed, {len({b[1] for b in bad if b[0] == 'case'})} differ")

    zero = rd(os.path.join(out, "zero.out"))
    outcomes(bad, "zero", zero, {i: "unit" for i, c in cases.items()
                                 if c["class"] == "valid" and c["iface"] == "full" and len(c["msg"]) == 64})
    tab, per = [], {}
    for i, z in ((i, zero[i]) for i in zero if i in pub):
        b = int(pub[i]["h2p_blocks"])
        d = (int(z["cpu"]) - int(pub[i]["plutigo_cpu"]), int(z["mem"]) - int(pub[i]["plutigo_mem"]))
        per.setdefault(b, set()).add(d)
        tab.append({"id": i, "h2p_blocks": b, "verifier_steps": pub[i]["plutigo_cpu"], "verifier_mem": pub[i]["plutigo_mem"],
                     "probe_steps": z["cpu"], "probe_mem": z["mem"], "overhead_steps": d[0], "overhead_mem": d[1]})
    if sorted(per) != [8, 9] or any(len(v) != 1 for v in per.values()):
        raise SystemExit(f"the probe's overhead is not one value at each of 8 and 9 blocks: {per}")
    (s8, m8), (s9, m9) = per[8].pop(), per[9].pop()
    ov = lambda k: (s8 + (k - 8) * (s9 - s8), m8 + (k - 8) * (m9 - m8))
    write(os.path.join(out, "probe-overhead.tsv"), list(tab[0]), tab)
    print(f"probe overhead: {s8 - 8 * (s9 - s8)} + {s9 - s8} * blocks steps, {m8 - 8 * (m9 - m8)} + {m9 - m8} * blocks memory")

    sp = rd(os.path.join(out, "spends.out"))
    outcomes(bad, "spend", sp, {i: "unit" for i in rd(os.path.join(TOP, "cases", "public-spends.tsv"))})
    ev = rd(os.path.join(TOP, "measurements", "evaluations.tsv"), "step")
    wr = [{"step": k, "txid": ev[k]["txid"], "vault_steps": ev[k]["cek_steps"], "vault_mem": ev[k]["cek_mem"],
           "bare_steps": sp[k]["cpu"], "bare_mem": sp[k]["mem"],
           "wrapper_steps": int(ev[k]["cek_steps"]) - int(sp[k]["cpu"]), "wrapper_mem": int(ev[k]["cek_mem"]) - int(sp[k]["mem"])}
          for k in sorted(sp)]
    write(os.path.join(out, "wrapper-overhead.tsv"), list(wr[0]), wr)
    ws, wm = max(r["wrapper_steps"] for r in wr), max(r["wrapper_mem"] for r in wr)

    pc = rd(os.path.join(TOP, "cases", "probe.tsv"))
    pr, pn = rd(os.path.join(out, "probe.out")), rd(os.path.join(out, "probe-nozero.out"))
    model_probe = {"min": ("true", "unit"), "max": ("true", "unit"), "s2zero": ("false", "error"), "cap": ("n/a", "error")}
    for i, c in pc.items():
        if model_probe.get(c["kind"]) != (c["python"], c["expect"]):
            bad.append(("probe", i, "kind", c["kind"], "python", c["python"], "expect", c["expect"]))
    outcomes(bad, "probe", pr, {i: c["expect"] for i, c in pc.items()})
    if set(pn) != set(pc) or any(pn[i]["expect"] != pc[i]["expect"] for i in set(pn) & set(pc)):
        bad.append(("probe-nozero", "jobs"))
    tab = []
    for i in sorted(set(pc) & set(pr) & set(pn), key=list(pc).index):
        c = pc[i]
        r, n = pr[i], pn[i]
        row = {"id": i, "kind": c["kind"], "blocks": c["blocks"], "rejected": c["rejected"], "python": c["python"],
               "probe": r["verdict"], "probe_steps": r["cpu"], "probe_mem": r["mem"],
               "nozero": n["verdict"], "nozero_steps": n["cpu"], "nozero_mem": n["mem"]}
        if c["kind"] in ("min", "max") and r["verdict"] == "unit":
            o = ov(int(c["blocks"]))
            bs, bm = int(r["cpu"]) - o[0], int(r["mem"]) - o[1]
            row.update(verifier_steps=bs, verifier_mem=bm, vault_steps=bs + ws, vault_mem=bm + wm,
                       vault_fits="yes" if bs + ws <= STEPS and bm + wm <= MEM else "no")
        else:
            row.update(verifier_steps="-", verifier_mem="-", vault_steps="-", vault_mem="-", vault_fits="-")
        if n["verdict"] != ("unit" if c["kind"] == "s2zero" else c["expect"]):
            bad.append(("probe-nozero", i, n["verdict"], c["expect"]))
        tab.append(row)
    write(os.path.join(out, "blocks-probe.tsv"), list(tab[0]), tab)
    if not filecmp.cmp(os.path.join(out, "public-spends.tsv"), os.path.join(TOP, "cases", "public-spends.tsv"), shallow=False):
        bad.append(("table", "public-spends.tsv"))
    for t in ("probe-overhead.tsv", "wrapper-overhead.tsv", "blocks-probe.tsv"):
        if not filecmp.cmp(os.path.join(out, t), os.path.join(TOP, "measurements", t), shallow=False):
            bad.append(("table", t))
    for b in bad:
        print("DIFFERS", *b)
    print("identical to measurements/" if not bad else f"{len(bad)} differences")
    sys.exit(1 if bad else 0)


if __name__ == "__main__":
    main()
