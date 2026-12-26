"""Cost of A1 (colll78-v8 with tr from the datum) by phase: the program cut at successive points, each cut
returning the value computed there, so that a cut's units are everything evaluated up to that point.

Usage: python3 -B src/phases.py OUTDIR      (writes OUTDIR/NN-label.flat.hex and OUTDIR/index.tsv)
"""
import os
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import v8lib as L  # noqa: E402
import tk  # noqa: E402

V = L.V


def big_case(t):
    return L.find_one(t, lambda x: x[0] == "case" and x[1][0] == "case" and x[1][2] == (V(119),))


def fields_upto(t, n):
    """The verifier returns field n-1 of constr0[M, Z, C, T1, H], having evaluated fields 0..n-1."""
    big = big_case(t)
    items = big[1][1][2][:n]
    vs = [990100 + i for i in range(n)]
    body = V(vs[-1])
    for v in reversed(vs):
        body = ("lam", v, body)
    return tk.replace(t, {id(big): ("case", ("constr", 0, tuple(items)), (body,))})


def v119_result(t):
    """The verifier returns v119 applied to the five fields (its constr0[w1 bytes] or constr1[])."""
    big = big_case(t)
    return tk.replace(t, {id(big): big[1]})


def in_v119(t, fn):
    """Apply fn to v119's term inside t (t already returning v119's result)."""
    lam = L.let_value(t, 119)
    return tk.replace(t, {id(lam): fn(lam)})


def v119_scrutinee(val):
    x = tk.find_lam(val, 660)
    for _ in range(5):
        x = x[2]
    assert x[0] == "case" and len(x[2]) == 2, x[0]
    return tk.replace(val, {id(x): x[1]})


def points():
    yield "entry", lambda t: L.truncate_after_let(t, 545)
    yield "hint-checks+par-input", lambda t: L.truncate_after_let(t, 547)
    yield "wide-perm-1", lambda t: L.truncate_after_let(t, 550)
    yield "wide-perms-2-6", lambda t: L.truncate_after_let(t, 559)
    yield "par-to-scalar", lambda t: L.truncate_in_lams(t, 562, 2, V(562))
    yield "M:matrix-sampler", lambda t: fields_upto(t, 1)
    yield "Z:z-bytes", lambda t: fields_upto(t, 2)
    yield "C:sample-in-ball", lambda t: fields_upto(t, 3)
    yield "T:t1", lambda t: fields_upto(t, 4)
    yield "H:hint", lambda t: fields_upto(t, 5)
    yield "v119-lets", lambda t: in_v119(v119_result(t), lambda lam: L.truncate_after_let(lam, 865))
    yield "v119-z-norm-pack", lambda t: in_v119(v119_result(t), lambda lam: L.truncate_in_lams(lam, 872, 2, V(872)))
    yield "v119-proj-row0", lambda t: in_v119(v119_result(t), lambda lam: L.truncate_in_lams(lam, 874, 2, V(874)))
    yield "v119-proj-row3", lambda t: in_v119(v119_result(t), lambda lam: L.truncate_in_lams(lam, 880, 2, V(880)))
    yield "v119-K(v882)", lambda t: in_v119(v119_result(t), lambda lam: L.truncate_after_let(lam, 882))
    yield "v119-conv", lambda t: in_v119(v119_result(t), v119_scrutinee)
    yield "v119-w1enc", lambda t: v119_result(t)
    yield "full", lambda t: t


def main():
    out = sys.argv[1]
    os.makedirs(out, exist_ok=True)
    version, a1 = L.load_a1()
    with open(os.path.join(out, "index.tsv"), "w") as idx:
        for n, (label, fn) in enumerate(points()):
            t = fn(a1)
            path = os.path.join(out, "%02d-%s.flat.hex" % (n, label.split(":")[0]))
            size = L.save(path, version, t)
            idx.write("%02d\t%s\t%s\t%d\n" % (n, label, path, size))
            print(n, label, size)


if __name__ == "__main__":
    L.unflat.run_deep(main)
