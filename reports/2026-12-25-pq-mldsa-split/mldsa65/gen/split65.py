"""The split ML-DSA-65 verifier (2026-12-25, split65): the cores of the three registration stages and of the spend, as
textual UPLC, built on the parametrised generator in gen/lm (logicalmechanism-try-20261210's generator, Apache-2.0,
re-parametrised for ML-DSA-65; see ../NOTICE).

    python3 -B -I gen/split65.py OUTDIR [FORM...]

writes OUTDIR/<name>.uplc for:
  coreA        lam pk.            smp ++ trs5   (23,040 + 200 bytes; error unless pk is 1,952 bytes)
                 smp: the 30 ExpandA streams' first 256 values below q, 3 bytes each (RejNTTPoly), stream n = 5 r + s
                 trs5: the SHAKE256 state after absorbing pk[0:680] (five blocks), 25 lanes little-endian (FIPS 202 bytes)
  coreB        lam smp.           A (the stored form, below; error unless smp is 23,040 bytes)
  coreC        lam trs5. lam pk.  tr = SHAKE256(pk, 64), finished from trs5 (ten more blocks)
  spend-FORM   lam D. lam msg. lam sig.   bool: FIPS 204 ML-DSA.Verify (pure, empty context) with D = tr ++ pk ++ A
  spend-slots64-mprime   TEST ONLY: the same with msg taken as M' itself (Verify_internal), for NIST's ACVP cases

All arguments are bytestrings. Stored forms of A (FORM):
  slots64   the verifier's own form: for row r, polynomial j, half h (h = 0: coefficients 128..255 as its slot integer's
            upper bytes ...; the order of az.Az's row integers), the 128-slot integer as 1,024 big-endian bytes;
            60 x 1,024 = 61,440 bytes. The spend reads each with one byteStringToInteger.
  slots32   the same slot values (all below 2^32 after the second fold) in 4-byte slots: 30,720 bytes. The spend widens
            them back to 8-byte slots (a doubling spread on each 512-byte half) before the same conversions.
  dense     the NTT-domain matrix as sampled (smp itself, 23,040 bytes): the spend runs coreB's transform itself.
coreB writes slots64 (coreB-slots32 writes slots32).
"""
import os
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.join(HERE, "lm"))
os.environ["MLDSA_PARAM"] = "65"
os.environ["MLDSA_TR"] = "datum"
os.environ.pop("MLDSA_DEBUG", None)

from u import *  # noqa: E402,F401
import keccak1 as K1  # noqa: E402
import kwide as KW  # noqa: E402
import bits as BT  # noqa: E402
import batch32 as B32  # noqa: E402
import mldsa as ML  # noqa: E402
import intt as IN  # noqa: E402
import az as AZ  # noqa: E402
import params as P  # noqa: E402
import perm  # noqa: E402
import verify as V  # noqa: E402

assert P.SET == "65" and P.TR_DATUM
PK_LEN, SIG_LEN, CT = P.PK_LEN, P.SIG_LEN, P.CT
SMP_LEN = 768 * P.NA                     # 23,040
TRS_LEN = 200
A_LEN = {"slots64": 1024 * 2 * P.L * P.K, "slots32": 512 * 2 * P.L * P.K, "dense": SMP_LEN}
HALVES = 2 * P.L                          # 10 half integers per row
TR_OFF, PK_OFF, A_OFF = 0, 64, 64 + PK_LEN   # D = tr ++ pk ++ A


class Batch32x(B32.Batch32):
    """batch32 with the transpose fed 109 lane strings instead of 105: the five permutations' 21 rate lanes, then lanes
    21..24 of the fifth (row 4, x = 1..4). Lane string c of state i lands at chunk 31 - i, byte 8 c, so state 1 (tr's
    SHAKE256) gets its whole state after five blocks at chunk 30, bytes 672..871."""

    def streams_fn(self):
        k, b = self.k, self.b
        def build():
            t = bi("appendByteString", Var("x"), k.zeros(19 * B32.LW))
            for a, bb, anti in self.plan:
                mask, delta = BT.index_mask(B32.NBITS_OUT, a, bb, anti)
                if delta % 8 == 0 and delta // 8 > 8192:
                    t = call(b.swap_bits_fn(), b.const(mask), delta, t)
                else:
                    t = b.delta_swap(t, b.const(mask), delta)
            return lam("x", t)
        return self.p.hoist("bStreams32x", build)

    def tail_lanes(self, s):
        """Lanes 21..24 (row 4, x = 1..4) of a state string."""
        return self.hot_cut(s, 4 * B32.ROW + B32.LW, 4 * B32.LW)


def kit():
    p = Pre()
    k = K1.Keccak1(p)
    kw = KW.KeccakW(p, k, P.W, True)
    b = BT.Bits(p, k)
    ba = Batch32x(p, k, kw, b)
    m = ML.Mldsa(p, k, b)
    it = IN.Intt(p, k, m)
    az = AZ.Az(p, k, b, m, it, perm.factory(p, k, b))
    return p, k, kw, b, ba, m, it, az


def cut(x, off, n):
    return bi("sliceByteString", off, n, x)


def app(x, y):
    return bi("appendByteString", x, y)


def add(x, y):
    return bi("addInteger", x, y)


def mul(x, y):
    return bi("multiplyInteger", x, y)


def checked(var, n, body):
    return if_(bi("equalsInteger", bi("lengthOfByteString", var), n), body, Err())


# ------------------------------------------------------------------------------------------------ stage A

def core_a():
    p, k, kw, b, ba, m, it, az = kit()
    pk = Var("pkb")

    def perms(prev, sp, i, states):
        if i == 5:
            return hashed(states)
        arg_ = prev if i == 0 else ap(k.xorT, prev, ba.inject(sp, i))
        return let(kw.permute(arg_), lambda s: perms(s, sp, i + 1, states + [s]), "ks")

    def hashed(states):
        cells = []
        for s in states:
            cells += ba.rate_cells(s)
        cells.append(ba.tail_lanes(states[4]))
        acc = V.accept_fn(p, k, m)

        def with_S(S):
            one = lam(["o", "sr"], call(acc, bih("sliceByteString", Var("o"), 840, S), Var("rho"), Var("sr")))
            offs = [ba.stream_off(n) for n in range(P.NA)]
            smp = App(Lam("rho", let(one, lambda st: k.cat(*[ap(st, offs[n], B(bytes([n % P.L, n // P.L])))
                                                            for n in range(P.NA)]), "st1")), cut(pk, 0, 32))
            return app(smp, cut(S, 1024 * 30 + 672, TRS_LEN))
        return let(ap(ba.streams_fn(), k.cat(*cells)), with_S, "S")

    body = ba.start(pk, k.zeros(CT), lambda s0, sp: perms(s0, sp, 0, []))
    return p, lam("pkb", checked(pk, PK_LEN, body))


# ------------------------------------------------------------------------------------------------ stage B

def transform(p, k, b, m, az, smp, cont):
    """cont(row): row(ro, body) hands body the row's ten half integers (az.Az's order) for the row at byte ro (10,240 r)
    of the slots64 layout."""
    return az.a_ints(smp, cont)


def compact32_fn(p, k, b):
    """1,024 bytes (128 slots of 8 bytes, each value below 2^32) -> 512 bytes: each slot's low 4 bytes, in order.
    Seven halving stages: at stage kk, groups of 2^kk words that are 2^(kk+1) words apart are closed up."""
    def build():
        t = ap(k.andF, b.const((bytes(4) + b"\xff" * 4) * 128), Var("x"))
        for kk in range(7):
            w = 4 << kk                                  # bytes per kept group after this stage's input
            t = ap(b.or_down_fn(), w, t)                 # x | x >> w bytes (towards the low end)
            unit = bytes(2 * w) + b"\xff" * (2 * w)      # keep the lower 2w bytes of every 4w
            t = ap(k.andF, b.const(unit * (1024 // len(unit))), t)
        return lam("x", bi("sliceByteString", 512, 512, t))
    return p.hoist("cmp32", build)


def widen32_fn(p, k, b):
    """512 bytes (128 words of 4 bytes) -> 1,024 bytes: word i in the low 4 bytes of slot i (the inverse of compact32)."""
    def build():
        t = app(k.zeros(512), Var("x"))
        for kk in range(6, -1, -1):
            w = 4 << kk
            t = ap(b.or_up_fn(), w, t)                   # x | x << w bytes (towards the high end)
            unit = bytes(w) + b"\xff" * w                # keep the lower w bytes of every 2w
            t = ap(k.andF, b.const(unit * (1024 // len(unit))), t)
        return lam("x", t)
    return p.hoist("wid32", build)


def core_b(form="slots64"):
    p, k, kw, b, ba, m, it, az = kit()
    smp = Var("smpb")
    conv = (lambda x: m.be_bytes(1024, x)) if form == "slots64" else \
        (lambda x: ap(compact32_fn(p, k, b), m.be_bytes(1024, x)))
    body = transform(p, k, b, m, az, smp, lambda a_row: k.cat(*[
        a_row(I(1024 * HALVES * r), lambda halves: k.cat(*[conv(x) for x in halves])) for r in range(P.K)]))
    return p, lam("smpb", checked(smp, SMP_LEN, body))


# ------------------------------------------------------------------------------------------------ stage C

def core_c():
    p, k, kw, b, ba, m, it, az = kit()
    trs, pk = Var("trsb"), Var("pkb")
    st = ap(k.swap8_fn(TRS_LEN), trs)
    s = ap(k.absorb_long_fn(), st, ap(k.pad_fn(), cut(pk, 680, PK_LEN - 680)))
    tr = ap(k.swap8_fn(64), ap(k.sl(0, 64), s))
    return p, lam(["trsb", "pkb"], checked(trs, TRS_LEN, checked(pk, PK_LEN, tr)))


# ------------------------------------------------------------------------------------------------ spend

def spend(form="slots64", mprime=False):
    p, k, kw, b, ba, m, it, az = kit()
    D, msg, sig, pk, tr = Var("Db"), Var("msgb"), Var("sigb"), Var("pkb"), Var("trb")
    ct = Var("ct")
    sub = lambda x, y: bi("subtractInteger", x, y)

    def after_hints(h):
        return let(m.z_slots(cut(sig, P.CT, P.L * P.ZPOLY)), lambda zs: lets(
            [m.be_int(cut(zs, 2048 * (P.L - 1 - s) + 1024 * (1 - half), 1024)) for s in range(P.L) for half in range(2)],
            lambda *xs: norm(h, list(xs)), prefix="x"), "zs")

    def norm(h, xs):
        t = with_a(lambda a_row, stride: rows(h, xs, a_row, stride))
        for x in xs:
            t = if_(ap(m.z_ok_fn(), x), t, FALSE)
        return t

    def with_a(cont):
        """cont(a_row, stride): a_row(ro, body) hands body the ten half integers of the row stored at byte ro of A
        (row r at stride * r)."""
        if form == "dense":
            return let(cut(D, A_OFF, SMP_LEN), lambda smp: transform(p, k, b, m, az, smp, lambda a_row: cont(
                a_row, 1024 * HALVES)), "smp")
        unit = 512 if form == "slots32" else 1024
        if form == "slots32":
            wid = widen32_fn(p, k, b)
            src = lambda ro, i: ap(wid, bih("sliceByteString", add(ro, unit * i), unit, Var("Ab")))
        else:
            src = lambda ro, i: bih("sliceByteString", add(ro, unit * i), unit, Var("Ab"))

        def a_row(ro, body):
            return body([m.be_int(src(ro, i)) for i in range(HALVES)])
        return App(Lam("Ab", cont(a_row, unit * HALVES)), cut(D, A_OFF, A_LEN[form]))

    def sib_first():
        pad = p.hoist("sibPad", lambda: bi("appendByteString", bi("consByteString", 0x1F, k.zeros(134 - P.CT)), B("80")))
        block = ap(k.swap8_fn(136), app(ct, pad))
        return ap(k.swap8_fn(136), ap(k.sl(0, 136), k.permute(app(block, k.zeros(64)))))

    def rows(h, xs, a_row, stride):
        pw, md, on = m.powers()
        gamma1 = p.hoist("vG1", lambda: bi("subtractInteger", mul(on[128], P.GAMMA1)))
        cc = ap(m.sib_fn(), sib_first(), m.sib_more(ct, 136))
        zs = [ap(gamma1, x) for x in xs]

        def with_all(t1s, *v):
            NL = P.L
            z = list(v[:2 * NL])
            zsum = list(v[2 * NL:3 * NL])
            cl, ch, cs = v[3 * NL], v[3 * NL + 1], v[3 * NL + 2]
            ro, to = Var("ro"), Var("to")
            tslice = lambda off: m.be_int(bih("sliceByteString", off, 1024, t1s))
            names = [f"a{j}{part}" for j in range(NL) for part in "lh"] + ["tl", "th"]
            al = [Var(f"a{j}l") for j in range(NL)]
            ah = [Var(f"a{j}h") for j in range(NL)]
            tl, th = Var("tl"), Var("th")

            def dot(us, vs, cu, tv):
                t = ap(cu, tv)
                for u_, v_ in zip(us, vs):
                    t = add(t, ap(v_, u_))
                return t

            def with_p(p0, p1):
                p2 = dot([add(al[j], ah[j]) for j in range(NL)], zsum, cs, add(tl, th))
                return ap(m.e_fn(), sub(p0, p1), sub(p2, add(p0, p1)))
            body = lets([dot(al, [z[2 * j] for j in range(NL)], cl, tl),
                         dot(ah, [z[2 * j + 1] for j in range(NL)], ch, th)], with_p, prefix="p")
            row = lam(["ro", "to"], a_row(ro, lambda halves: lets(
                halves + [tslice(add(to, 1024)), tslice(to)], lambda *_: body, names=names)))

            def with_row(rw):
                es = [ap(rw, stride * r, 2048 * (P.K - 1 - r)) for r in range(P.K)]
                top = P.K - 4
                eall = bi("appendByteString", ap(m.compact8_fn(256 * top), k.cat(*reversed(es[4:]))),
                          ap(m.compact8_fn(1024), k.cat(es[3], es[2], es[1], es[0])))
                return final(ap(m.w1_fn(), eall, h))
            return let(row, with_row, "row")

        def with_z(*z):
            times = lambda x: bi("multiplyInteger", x)
            return let(cc, lambda ccv: m.c_halves(ccv, lambda cl, ch: lets(
                [m.t1_slots(cut(pk, 32, 320 * P.K))] + [times(x) for x in z]
                + [times(add(z[2 * j], z[2 * j + 1])) for j in range(P.L)]
                + [times(cl), times(ch), times(add(cl, ch))], with_all, prefix="r")), "cc")
        return lets(zs, with_z, prefix="zv")

    def final(w1):
        mu = k.shake256_var(app(tr, msg if mprime else app(B("0000"), msg)), 64, lambda padded: ap(k.swap8_any_fn(1360), padded))
        pad_c = p.hoist("vPadC", lambda: app(bi("consByteString", 0x1F, k.zeros(118)), B("80")))
        blocks = ap(k.swap8_fn(952), app(mu, app(w1, pad_c)))
        cp = ap(k.swap8_fn(P.CT), ap(k.sl(0, P.CT), ap(k.absorb_fn(), k.zeros(200), blocks)))
        return bi("equalsByteString", cp, ct)

    main = App(Lam("ct", ap(m.hints_fn(), cut(sig, P.HINT_OFF, P.OMEGA + P.K), lam("h", after_hints(Var("h"))))),
               cut(sig, 0, P.CT))
    dlen = A_OFF + A_LEN[form]
    body = if_(bi("equalsInteger", bi("lengthOfByteString", D), dlen),
               if_(bi("equalsInteger", bi("lengthOfByteString", sig), SIG_LEN), main, FALSE), FALSE)
    body = App(Lam("pkb", App(Lam("trb", body), cut(D, TR_OFF, 64))), cut(D, PK_OFF, PK_LEN))
    return p, lam(["Db", "msgb", "sigb"], body)


BUILDERS = {
    "coreA": core_a,
    "coreB": lambda: core_b("slots64"),
    "coreB-slots32": lambda: core_b("slots32"),
    "coreC": core_c,
    "spend-slots64": lambda: spend("slots64"),
    "spend-slots32": lambda: spend("slots32"),
    "spend-dense": lambda: spend("dense"),
    "spend-slots64-mprime": lambda: spend("slots64", mprime=True),
}


def main():
    out = sys.argv[1]
    names = sys.argv[2:] or list(BUILDERS)
    os.makedirs(out, exist_ok=True)
    for name in names:
        p, t = BUILDERS[name]()
        path = os.path.join(out, name + ".uplc")
        with open(path, "w") as f:
            f.write(program(p.wrap(t)))
        print("wrote", path, count_nodes(p.wrap(t)), "nodes")


if __name__ == "__main__":
    main()
