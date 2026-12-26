"""The whole verifier: FIPS 204 Algorithm 3 (pure, empty context: M' = 00 00 msg) on top of
Algorithm 8. `verifier()` returns (prelude, body); the body uses the variables pk, msg, sig
(Data)."""
from u import *
import keccak1 as K1
import kwide as KW
import bits as BT
import batch as BA
import mldsa as ML
import intt as IN
import az as AZ
import params as P
import os

Q = 8380417
DEBUG = os.environ.get("MLDSA_DEBUG", "")   # tests only: return an intermediate value


def accept_fn(p, k, m, limit=840):
    """One ExpandA stream -> seed data -> its first 256 values below q as 768 bytes
    (RejNTTPoly, Algorithm 30: 23 bits per 3 bytes, values of q or more are dropped).

    The five blocks from the batch (840 bytes) are tested at once: adding 2^23 - q to every
    24-bit group carries into bit 23 exactly for a rejected group. Rejected groups are cut out,
    last one first. If fewer than 256 values are left, the stream is squeezed again from its
    seed on the single-state code, block by block, for as long as it takes.
    Arguments of the returned function: st (840 bytes), rho (32 bytes), sr (the two index bytes).
    `limit` (tests only) makes it look at fewer bytes of the batch, to exercise the second path."""
    def build():
        m7f = k.rep("vM7f", B("ffff7f"), 280)
        m80 = k.rep("vM80", B("000080"), 280)
        addc = p.hoist("vAddc", lambda: bi("multiplyInteger", (1 << 23) - Q,
                                           m.le_int(k.rep("vOne24", B("010000"), 280))))
        z840 = k.zeros(840)
        # the builtins of the common path with their constant argument already applied
        and7f = p.hoist("vA7f", lambda: ap(k.andF, m7f))
        and80 = p.hoist("vA80", lambda: ap(k.andF, m80))
        add_c = p.hoist("vAc", lambda: bi("addInteger", addc))
        le840 = p.hoist("vLe840", lambda: bi("integerToByteString", FALSE, 840))
        is_clean = p.hoist("vClean", lambda: bi("equalsByteString", z840))
        flags = lambda v: ap(and80, ap(le840, ap(add_c, m.le_int(v))))
        # cut the flagged groups out of v (840 bytes at the start), last first
        fix = p.hoist("vFix", lambda: lam(["go", "v", "fl"], if_(
            bi("equalsByteString", Var("fl"), z840), Var("v"),
            let(bi("findFirstSetBit", Var("fl")), lambda i: let(
                bi("subtractInteger", 837, bi("divideInteger", i, 8)), lambda off: ap(
                    Var("go"), Var("go"),
                    bi("appendByteString", bi("sliceByteString", 0, off, Var("v")),
                       bi("sliceByteString", bi("addInteger", off, 3), 840, Var("v"))),
                    bi("writeBits", Var("fl"), ap(Force(Bi("mkCons")), i, NIL_INT), FALSE)), "off"), "i"))))
        length = lambda x: bi("lengthOfByteString", x)
        # one more block of a stream: 168 stream bytes -> its good groups
        def block_values(blk):
            v = ap(k.andF, m7f, bi("appendByteString", blk, k.zeros(672)))
            return let(v, lambda v: let(ap(fix, fix, v, flags(v)), lambda r: bi(
                "sliceByteString", 0, bi("subtractInteger", length(r), 672), r), "r"), "v")
        def again():
            rho, sr = Var("rho"), Var("sr")
            pad = p.hoist("vPad128", lambda: bi("appendByteString", bi("consByteString", 0x1F, k.zeros(132)), B("80")))
            seed = ap(k.sl(0, 168), ap(k.swap_fn(), bi("appendByteString", rho, bi("appendByteString", sr, pad))))
            loop = lam(["go", "s", "acc"], let(
                bi("appendByteString", Var("acc"),
                   block_values(ap(k.sl(0, 168), ap(k.swap_fn(), ap(k.sl(0, 168), Var("s")))))),
                lambda acc: if_(bi("lessThanInteger", length(acc), 768),
                                ap(Var("go"), Var("go"), k.permute(Var("s")), acc),
                                ap(k.sl(0, 768), acc)), "acc"))
            return let(loop, lambda g: ap(g, g, k.permute(bi("appendByteString", seed, k.zeros(32))), B(b"")), "sq")
        def with_v(v):
            def flagged(f):
                r = ap(fix, fix, v, f)
                if limit != 840:
                    r = let(r, lambda r_: bi("sliceByteString", 0, bi("subtractInteger", length(r_), 840 - limit), r_), "r")
                return let(r, lambda r_: if_(bi("lessThanInteger", length(r_), 768), again(), ap(k.sl(0, 768), r_)), "r")
            if limit != 840:
                return let(flags(v), flagged, "fl")
            return let(flags(v), lambda f: if_(ap(is_clean, f), ap(k.sl(0, 768), v), flagged(f)), "fl")
        st = Var("st")
        if limit != 840:
            st = bi("appendByteString", bi("sliceByteString", 0, limit, st), k.zeros(840 - limit))
        return lam(["st", "rho", "sr"], let(ap(and7f, st), with_v, "v"))
    return p.hoist(f"vAccept{limit}", build)


def verifier(permute_factory=None):
    import perm
    permute_factory = permute_factory or perm.factory
    p = Pre()
    k = K1.Keccak1(p)
    kw = KW.KeccakW(p, k, P.W, True)
    b = BT.Bits(p, k)
    if P.SET == "44":
        ba = BA.Batch(p, k, kw, b)
    else:
        import batch32 as B32
        ba = B32.Batch32(p, k, kw, b)
    m = ML.Mldsa(p, k, b)
    it = IN.Intt(p, k, m)
    az = AZ.Az(p, k, b, m, it, permute_factory(p, k, b))
    cut = lambda x, off, n: bi("sliceByteString", off, n, x)
    app = lambda x, y: bi("appendByteString", x, y)
    add = lambda x, y: bi("addInteger", x, y)
    mul = lambda x, y: bi("multiplyInteger", x, y)
    pk, msg, sig = Var("pkb"), Var("msgb"), Var("sigb")
    ct = Var("ct")

    def after_hints(h):
        if DEBUG == "Phints":
            return h
        # gamma1 - z as eight integers of 128 slots: the lower and the upper half of each polynomial
        if DEBUG == "zs":
            return m.z_slots(cut(sig, P.CT, P.L * P.ZPOLY))
        return let(m.z_slots(cut(sig, P.CT, P.L * P.ZPOLY)), lambda zs: lets(
            [m.be_int(cut(zs, 2048 * (P.L - 1 - s) + 1024 * (1 - half), 1024)) for s in range(P.L) for half in range(2)],
            lambda *xs: norm(h, list(xs)), prefix="x"), "zs")

    def norm(h, xs):
        if DEBUG == "Pz":
            return TRUE
        if DEBUG == "zok":
            return k.cat(*[if_(ap(m.z_ok_fn(), x), B("01"), B("00")) for x in xs])
        if DEBUG == "zokb":
            fn = m.z_ok_fn()
            return k.cat(*[m.be_bytes(1024, x) for x in xs[:1]])
        t = TRUE if DEBUG == "Pnorm" else ba.start(pk, ct, lambda s0, sp: s0 if DEBUG == "s0" else permute(h, xs, s0, sp, 0, []))
        for x in xs:
            if DEBUG == "nonorm":
                break
            t = if_(ap(m.z_ok_fn(), x), t, FALSE)
        return t

    def permute(h, xs, prev, sp, i, states):
        if i == 5:
            return states[4] if DEBUG == "Pperm" else hashed(h, xs, states)
        arg_ = prev if i == 0 else ap(k.xorT, prev, ba.inject(sp, i))
        return let(kw.permute(arg_), lambda s: permute(h, xs, s, sp, i + 1, states + [s]), "ks")

    def hashed(h, xs, states):
        cells = []
        for s in states:
            cells += ba.rate_cells(s)
        acc = accept_fn(p, k, m)
        def with_S(S):
            if DEBUG == "PS":
                return S
            if P.SET == "44":
                one = lam(["o", "sr"], call(acc, app(bih("sliceByteString", Var("o"), 512, S),
                                                     bih("sliceByteString", add(Var("o"), 8192), 328, S)),
                                            Var("rho"), Var("sr")))
                offs = [512 * (15 - (n ^ 4)) for n in range(16)]
            else:
                one = lam(["o", "sr"], call(acc, bih("sliceByteString", Var("o"), 840, S), Var("rho"), Var("sr")))
                offs = [ba.stream_off(n) for n in range(P.NA)]
            return App(Lam("rho", let(one, lambda st: let(
                k.cat(*[ap(st, offs[n], B(bytes([n % P.L, n // P.L]))) for n in range(P.NA)]),
                lambda smp: smp if DEBUG == "smp" else (sib_dbg(S, states) if DEBUG == "sib" else
                    az.a_ints(smp, lambda a_row: TRUE if DEBUG == "Paint" else a_dbg(a_row) if DEBUG.startswith("a") else rows(h, xs, states, a_row, S))),
                "smp"), "st1")), cut(pk, 0, 32))
        return let(ap(ba.streams_fn(), k.cat(*cells)), with_S, "S")

    def sib_dbg(S, states):
        if P.SET == "44":
            return ap(k.swap8_fn(136), ba.take_state(states[0], 17, range(17)))
        return ba.sib_block(S)

    def a_dbg(a_row):
        # DEBUG=aR: row R of A, its 2L half integers as 1,024-byte big-endian strings, concatenated
        r = int(DEBUG[1:])
        return a_row(I(2048 * P.L * r), lambda halves: k.cat(*[m.be_bytes(1024, x) for x in halves]))

    def rows(h, xs, states, a_row, S):
        """w = A z - 2^13 c t1, one row at a time, on half polynomials: with u = u0 + X^128 u1
        and v = v0 + X^128 v1, u v = u0 v0 - u1 v1 + X^128 (u0 v1 + u1 v0) modulo X^256 + 1, and
        the middle part is (u0 + u1)(v0 + v1) - u0 v0 - u1 v1: three products of 128 slots for
        each of the five terms of a row. e_fn folds the two parts and reduces."""
        pw, md, on = m.powers()
        gamma1 = p.hoist("vG1", lambda: bi("subtractInteger", mul(on[128], P.GAMMA1)))
        sub = lambda x, y: bi("subtractInteger", x, y)
        if P.SET == "44":
            sib_block = ap(k.swap8_fn(136), ba.take_state(states[0], 17, range(17)))
        else:
            sib_block = ba.sib_block(S)
        cc = ap(m.sib_fn(), sib_block, m.sib_more(ct, 136))
        zs = [ap(gamma1, x) for x in xs]                      # z as signed halves: lo, hi per polynomial

        def with_all(t1s, *v):
            if DEBUG == "Ppre":
                return TRUE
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
            def dot(us, vs, cu, tv):          # vs and cu are multiplyInteger applied to a factor
                t = ap(cu, tv)
                for u_, v_ in zip(us, vs):
                    t = add(t, ap(v_, u_))
                return t
            def with_p(p0, p1):
                p2 = dot([add(al[j], ah[j]) for j in range(NL)], zsum, cs, add(tl, th))
                if DEBUG == "Pprod":
                    return if_(bi("equalsInteger", sub(p2, add(p0, p1)), 0), B(""), B(""))
                return ap(m.e_fn(), sub(p0, p1), sub(p2, add(p0, p1)))
            body = lets([dot(al, [z[2 * j] for j in range(NL)], cl, tl),
                         dot(ah, [z[2 * j + 1] for j in range(NL)], ch, th)], with_p, prefix="p")
            # ro: where the row's four polynomials of A start (8,192 bytes per row);
            # to: where its polynomial of t1 starts
            row = lam(["ro", "to"], a_row(ro, lambda halves: lets(
                halves + [tslice(add(to, 1024)), tslice(to)], lambda *_: body, names=names)))
            def with_row(rw):
                es = [ap(rw, 2048 * P.L * r, 2048 * (P.K - 1 - r)) for r in range(P.K)]
                if DEBUG == "Prow":
                    return TRUE
                if DEBUG == "Parows":
                    # every half of every row bound (so converted and folded), nothing multiplied
                    return k.cat(*[a_row(I(2048 * P.L * r), lambda halves: lets(halves, lambda *_: B(""), prefix="ah"))
                                   for r in range(P.K)])
                if DEBUG == "Pprod":
                    return k.cat(*es)
                if P.K == 4:
                    eall = ap(m.compact8_fn(1024), k.cat(es[3], es[2], es[1], es[0]))
                else:
                    top = P.K - 4
                    eall = bi("appendByteString", ap(m.compact8_fn(256 * top), k.cat(*reversed(es[4:]))),
                              ap(m.compact8_fn(1024), k.cat(es[3], es[2], es[1], es[0])))
                if DEBUG == "e":
                    return eall
                if DEBUG == "h":
                    return h
                if DEBUG == "w1":
                    return ap(m.w1_fn(), eall, h)
                return final(ap(m.w1_fn(), eall, h), states[4])
            return let(row, with_row, "row")

        def with_z(*z):
            times = lambda x: bi("multiplyInteger", x)
            if DEBUG == "Pz2":
                return TRUE
            return let(cc, lambda ccv: TRUE if DEBUG == "Pcc" else m.c_halves(ccv, lambda cl, ch: lets(
                [m.t1_slots(cut(pk, 32, 320 * P.K))] + [times(x) for x in z]
                + [times(add(z[2 * j], z[2 * j + 1])) for j in range(P.L)]
                + [times(cl), times(ch), times(add(cl, ch))], with_all, prefix="r")), "cc")
        return lets(zs, with_z, prefix="zv")

    def final(w1, s5):
        if P.TR_DATUM:
            tr = Var("trb")
        else:
            assert P.SET == "44", "tr computed: ML-DSA-44 only (ML-DSA-65 takes tr from the datum)"
            tr_state = ba.take_state(s5, 16, range(25))
            pad_tr = p.hoist("vPadTr", lambda: app(bi("consByteString", 0x1F, k.zeros(46)), B("80")))
            tail = ap(k.swap8_fn(680), app(cut(pk, 680, 632), pad_tr))
            tr = ap(k.swap8_fn(64), ap(k.sl(0, 64), ap(k.absorb_fn(), tr_state, tail)))
        # DEBUG=mprime (tests only): msg is M' itself, for FIPS 204 vectors of other contexts and of ML-DSA.Verify_internal
        mu = k.shake256_var(app(tr, msg if DEBUG == "mprime" else app(B("0000"), msg)), 64, lambda padded: ap(k.swap8_any_fn(1360), padded))
        pad_c = p.hoist("vPadC", lambda: app(bi("consByteString", 0x1F, k.zeros(118)), B("80")))
        blocks = ap(k.swap8_fn(952), app(mu, app(w1, pad_c)))
        cp = ap(k.swap8_fn(P.CT), ap(k.sl(0, P.CT), ap(k.absorb_fn(), k.zeros(200), blocks)))
        if DEBUG == "cp":
            return cp
        if DEBUG == "mu":
            return mu
        return bi("equalsByteString", cp, ct)

    main = let(cut(sig, 0, P.CT), lambda c_: ap(m.hints_fn(), cut(sig, P.HINT_OFF, P.OMEGA + P.K), lam("h", after_hints(Var("h")))), "ctx")
    # `ct` is bound under a fixed name so the nested builders can refer to it
    main = App(Lam("ct", ap(m.hints_fn(), cut(sig, P.HINT_OFF, P.OMEGA + P.K), lam("h", after_hints(Var("h"))))), cut(sig, 0, P.CT))
    body = if_(bi("equalsInteger", bi("lengthOfByteString", pk), P.PK_LEN),
               if_(bi("equalsInteger", bi("lengthOfByteString", sig), P.SIG_LEN), main, FALSE), FALSE)
    if P.TR_DATUM:
        # the first argument is the datum Constr 0 [B pk, B tr] (the A1 prototype's entry): pk and tr from its fields
        fields = Var("dfl")
        body = App(Lam("pkb", App(Lam("trb", App(Lam("msgb", App(Lam("sigb", body), bi("unBData", Var("sig")))),
                                                 bi("unBData", Var("msg")))),
                                  bi("unBData", ap(Force(Bi("headList")), ap(Force(Bi("tailList")), fields))))),
                   bi("unBData", ap(Force(Bi("headList")), fields)))
        body = App(Lam("dfl", body), ap(Force(Force(Bi("sndPair"))), bi("unConstrData", Var("pk"))))
        return p, body
    body = App(Lam("pkb", App(Lam("msgb", App(Lam("sigb", body), bi("unBData", Var("sig")))),
                              bi("unBData", Var("msg")))), bi("unBData", Var("pk")))
    return p, body
