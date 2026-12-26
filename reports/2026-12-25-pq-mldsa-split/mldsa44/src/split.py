"""The split ML-DSA-44 guard: registration (ExpandA and the kernel projection, once per key) and spend (per
signature), both cut from colll78-v8-20261218 (through A1, src/cut_tr.py) with try15's tools.

  D = tr ‖ pk ‖ K: tr = SHAKE256(pk, 64) (64 B), pk (1,312 B), K = v8's precomputed kernel matrix v882 (14,336 B),
  a function of A = ExpandA(ρ) only.

Programs (flat hex, Plutus V3 1.1.0):
  reg-core:   λpkData. B-less bytestring D           (registration's computation, pk -> D)
  spend:      λDData. λmsgData. λsigData. bool       (verification with K from D, no ExpandA)
  sib-test:   λcData. bytestring R                    (tests: v8's scalar Keccak on one block, read back with INV)

Usage: python3 -B src/split.py OUTDIR
"""
import os
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import v8lib as L  # noqa: E402
import tk  # noqa: E402

V, I, BS, ap, bi = L.V, L.I, L.BS, L.ap, L.bi

# new binder ids, above every id show.named hands out for v8
NEXT = [991000]


def fresh():
    NEXT[0] += 1
    return NEXT[0]


def lam(f):
    v = fresh()
    return ("lam", v, f(V(v)))


def let(value, f):
    v = fresh()
    return ("app", ("lam", v, f(V(v))), value)


def force(t, n=1):
    for _ in range(n):
        t = ("force", t)
    return t


def b(name, *a):
    return bi(name, *a)


# v8's forward conversion (v336) is five masked moves, drop d bytes then mask m (8-byte pattern repeated):
FORWARD = [(80, "596965acb4b2d65a"), (64, "8b232cc5919662c8"), (32, "42f81fa17c0fd0be"), (16, "4518a2a28c515146"),
           (8, "6db24936d9249b6c")]


def inv_conv():
    """INV: v8's interleaved 200-byte scalar Keccak state -> the ordinary reversed state (200 bytes, the reverse of the
    standard state bytes). The same five moves on the doubled state with every mask complemented: each bit moves by
    200 bytes less its forward displacement (try15 README, "In the inverse direction, swapping both arms")."""
    def step(d, mask_hex):
        comp = bytes(255 - x for x in bytes.fromhex(mask_hex))
        m = ap(V(37), ap(V(105), BS(comp)))  # 1,152 bytes, as v134 builds its masks
        return lam(lambda x: b("xorByteString", ("con", "bool", False),
                               b("andByteString", ("con", "bool", False), m,
                                 b("xorByteString", ("con", "bool", False), b("sliceByteString", I(d), I(65536), x), x)),
                               x))
    steps = [step(d, m) for d, m in FORWARD]

    def body(x):
        t = b("appendByteString", x, x)
        for s in steps:
            t = ap(s, t)
        return t
    return lam(body)


def rev(n, x):
    """reverse(x), zero-padded at the front to n bytes: v96(n, v110(x))."""
    return ap(V(96), I(n), ap(V(110), x))


def entry_lam(t):
    return tk.find_lam(t, 990002)


def program_with_entry(t, new_entry):
    """t with the verifier's entry λd. λmsg. λsig. ... replaced by new_entry."""
    e = entry_lam(t)
    return tk.replace(t, {id(e): new_entry})


def sib_test(t):
    """λcData. INV(v335(v336(AA))) with A = reverse(c ‖ 1F ‖ 0.. ‖ 80) on 200 bytes (one SHAKE256 block)."""
    inv = inv_conv()

    def body(cd):
        def with_c(c):
            blk = b("appendByteString", c, b("appendByteString", BS(b"\x1f"),
                                             b("appendByteString", b("replicateByte", I(136 - 2 - 32), I(0)), BS(b"\x80"))))
            a = rev(200, blk)
            s1 = ap(V(335), ap(V(336), b("appendByteString", a, a)))
            return ap(inv, s1)
        return let(b("unBData", cd), with_c)
    return program_with_entry(t, lam(body))


import phases  # noqa: E402


def k_extract(t):
    """A1 cut so that it returns v882 (K) for a valid (pk, tr, msg, sig): v8's own computation of K, the reference the
    registration's output is checked against."""
    t = phases.v119_result(t)

    def fn(val):
        x = tk.find_lam(val, 660)
        for _ in range(5):
            x = x[2]
        assert x[0] == "case" and len(x[2]) == 2
        val = tk.replace(val, {id(x): x[1]})
        return L.truncate_after_let(val, 882)
    return phases.in_v119(t, fn)


def main_branch(t):
    """The hint-check case's first alternative: the let chain from v547 on (ExpandA's parallel Keccak and the rest)."""
    node, vs, a, _ = L.let_chain_node(t, 547)
    return node


def spend_dense(t):
    """A1 -> the spend with the matrix stored dense: λD. λmsg. λsig. bool, D = B (tr ‖ pk ‖ M), M Â in v660's layout
    (12,335 bytes, see proj); the spend runs v8's projection M -> K itself."""
    return spend(t, dense=True)


def spend(t, dense=False):
    """A1 -> the spend: λD. λmsg. λsig. bool, D = B (tr ‖ pk ‖ K)."""
    big = phases.big_case(t)
    fields = list(big[1][1][2])          # M, Z, C, T1, H
    cases = big[2]                       # \v616 -> final hash ; bool:False
    KV, DV = fresh(), 990003
    inv = inv_conv()
    INV = fresh()

    # C': SampleInBall from v8's scalar Keccak: S1 = v335(v336(AA)), v564 = INV(S1)[64:200], refills scalar
    C = fields[2]
    refill = L.find_one(C, lambda x: x[0] == "case" and len(x[2]) == 1 and x[2][0][0] == "lam" and x[2][0][1] == 605)
    # the refill application: v600(v600, appendByteString(v601, v96(v88, v110(v20(v88, REFILL)))), v462(v602))
    rapp = L.find_one(C, lambda x: L.is_app(x, 600, 3) and any(y is refill for y in tk.walk(x)))
    _, v601app, nextstate = L.args(rapp, 3)
    S2 = fresh()
    new_rapp = ("app", ("lam", S2, ap(V(600), V(600),
                                       b("appendByteString", V(601),
                                         rev(136, b("sliceByteString", I(64), I(136), ap(V(INV), V(S2))))),
                                       V(S2))),
                ap(V(335), V(602)))
    C = tk.replace(C, {id(rapp): new_rapp})
    # the loop's start: v599(v599, v96(v13, v110(v114(v564))), v559) -> state S1
    start = L.find_one(C, lambda x: L.is_app(x, 599, 3))
    S1, V564 = fresh(), fresh()
    a0, a1_, a2 = L.args(start, 3)
    assert a2 == V(559), a2
    C = tk.replace(C, {id(start): ap(V(599), a0, a1_, V(S1))})
    # v564 -> V564 everywhere in C
    C = tk.replace(C, {id(x): V(V564) for x in tk.walk(C) if x == V(564)})
    ct = b("sliceByteString", I(0), I(32), V(537))
    blk = b("appendByteString", ct, b("appendByteString", BS(b"\x1f"),
                                      b("appendByteString", b("replicateByte", I(136 - 2 - 32), I(0)), BS(b"\x80"))))
    A = fresh()
    C = ("app", ("lam", A,
                 ("app", ("lam", S1,
                          ("app", ("lam", V564, C),
                           b("sliceByteString", I(64), I(136), ap(V(INV), V(S1))))),
                  ap(V(335), ap(V(336), b("appendByteString", V(A), V(A)))))),
         rev(200, blk))
    fields[0] = V(KV)
    fields[2] = C
    new_big = ("case", ("case", ("constr", 0, tuple(fields)), big[1][2]), cases)
    mb = main_branch(t)
    t = tk.replace(t, {id(mb): ("app", ("lam", INV, new_big), inv)})

    # v119: K arrives as v660; drop the projection (v864 x4) and take v882 = v660
    val = L.let_value(t, 119) if not dense else None
    if dense:
        pass
    else:
        x864 = L.find_one(val, lambda x: x[0] == "case" and x[1] == ap(V(864), I(0)))
        _, inner = L.lam_chain(val, 880, 2)
        blk882 = inner[2]
        node882, vs, a, _ = L.let_chain_node(blk882, 882)
        new882 = tk.replace(blk882, {id(a[vs.index(882)]): V(660)})
        val2 = tk.replace(val, {id(x864): new882})
        t = tk.replace(t, {id(val): val2})

    # entry: D = unBData(d); pk = D[64:1376]; tr = D[0:64]; K = D[1376:15712]
    e = entry_lam(t)
    body = e[2][2][2]
    lets, rest = cut_lets(body)
    assert [v for v, _ in lets][:5] == [990003, 533, 990001, 536, 537], [v for v, _ in lets]
    new_lets = [(DV, b("unBData", V(990002))),
                (536, b("sliceByteString", I(64), I(1312), V(DV))),
                (KV, b("sliceByteString", I(1376), I(12335 if dense else 14336), V(DV))),
                (537, lets[4][1])] + lets[5:]
    new_body = tk.lets(new_lets, rest)
    new_body = tk.replace(new_body, {id(x): b("sliceByteString", I(0), I(64), V(DV))
                                     for x in tk.walk(new_body) if x == b("unBData", V(990001))})
    t = tk.replace(t, {id(e): ("lam", 990002, ("lam", 534, ("lam", 535, new_body)))})
    return t


def proj(t):
    """A1 -> λMData. K: v8's projection alone (v119's K path) applied to a matrix in v660's layout (12,335 bytes:
    47 zero bytes, then the 16 polynomials Â[r][3-s] for r, s = 0..3, each its 256 coefficients last first, three
    bytes big-endian). Used to put a chosen (forged) matrix into the kernel layout."""
    return reg_core(t, matrix_input=True)


def reg_core(t, matrix_input=False):
    """A1 -> the registration's computation: λpkData. D, D = tr ‖ pk ‖ K[0:14336] (15,712 B), or False when pk is
    not 1,312 bytes. ExpandA runs as in v8 (16-stream Keccak, with pk's first six blocks riding along); tr finishes
    with v8's own scalar tail (v8's v617 and the trState expression A1 cut), read back with INV; K is v119's v882."""
    big = phases.big_case(t)
    fields = list(big[1][1][2])          # M, Z, C, T1, H
    inv = inv_conv()

    # v119 returns v882 from v660 alone: its scrutinee block with the z chain (v854...) replaced by the projection
    val = L.let_value(t, 119)
    lam660 = tk.find_lam(val, 660)
    x = lam660
    for _ in range(5):
        x = x[2]
    assert x[0] == "case" and len(x[2]) == 2
    scrut = x[1]
    x864 = L.find_one(scrut, lambda y: y[0] == "case" and y[1] == ap(V(864), I(0)))
    _, inner = L.lam_chain(scrut, 880, 2)
    blk882 = inner[2]
    k_only = L.truncate_after_let(blk882, 882)
    x864b = tk.replace(x864, {id(blk882): k_only})
    chain = L.find_one(scrut, lambda y: L.is_app(y, 854, 2) and y[2][0] == "lam" and y[2][1] == 866)
    scrut2 = tk.replace(scrut, {id(chain): x864b})
    val2 = tk.replace(val, {id(x): scrut2})
    t = tk.replace(t, {id(val): val2})

    K, TRS, R, P617 = fresh(), fresh(), fresh(), fresh()
    # v8's v617: pk's last 496 bytes, padded (1F ... 80), reversed (four 136-byte blocks, last block first)
    v617 = ap(V(112), V(512), ap(V(96), I(544), ap(V(110), b("appendByteString",
                                                                 b("sliceByteString", V(517), V(517), V(536)), V(527)))))
    # v8's trState: the parallel state after six blocks (v563's first 200 bytes), three more blocks (v530), the last
    trs = ap(V(335), ap(V(109), ap(V(336), ap(V(89), ap(V(466), ap(V(464), V(P617))))),
                        ap(V(530), ap(V(94), V(P617)), V(467), ap(V(109), ap(V(101), V(85), V(563))))))
    empty = BS(b"")
    if matrix_input:
        body = b("sliceByteString", I(0), I(14336), ap(V(119), b("unBData", V(990002)), empty, empty, empty, empty))
        t = tk.replace(t, {id(big): body})
        e = entry_lam(t)
        lets, rest = cut_lets(e[2][2][2])
        new_lets = [(536, b("replicateByte", I(1312), I(0))), (537, b("replicateByte", I(2420), I(0)))] + lets[5:]
        return tk.replace(t, {id(e): ("lam", 990002, tk.lets(new_lets, rest))})
    body = tk.lets([(K, ap(V(119), fields[0], empty, empty, empty, empty)),
                    (P617, v617), (TRS, trs), (R, ap(inv, V(TRS)))],
                   b("appendByteString", rev(64, b("sliceByteString", I(136), I(64), V(R))),
                     b("appendByteString", V(536), b("sliceByteString", I(0), I(14336), V(K)))))
    t = tk.replace(t, {id(big): body})

    # entry: λpkData; v536 = unBData(pkData); v537 = 2,420 zero bytes (the parallel input reads sig[0:128])
    e = entry_lam(t)
    lets, rest = cut_lets(e[2][2][2])
    assert [v for v, _ in lets][:5] == [990003, 533, 990001, 536, 537], [v for v, _ in lets]
    new_lets = [(536, b("unBData", V(990002))), (537, b("replicateByte", I(2420), I(0)))] + lets[5:]
    return tk.replace(t, {id(e): ("lam", 990002, tk.lets(new_lets, rest))})


def cut_lets(t):
    """[(id, value)] of the applied-lambda lets at the head of t, and the body."""
    out = []
    while t[0] == "app" and t[1][0] == "lam":
        out.append((t[1][1], t[2]))
        t = t[1][2]
    return out, t


def main():
    out = sys.argv[1]
    os.makedirs(out, exist_ok=True)
    version, a1 = L.load_a1()
    for name, fn in (("sib-test", sib_test), ("k-extract", k_extract), ("spend", spend), ("reg-core", reg_core),
                     ("proj", proj), ("spend-dense", spend_dense)):
        t = fn(a1)
        t, removed = L.drop_unused2(t)
        n = L.save(os.path.join(out, name + ".flat.hex"), version, t)
        print(name, n, "B, dropped", removed)


if __name__ == "__main__":
    L.unflat.run_deep(main)
