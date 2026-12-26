"""The ML-DSA-44 verifier's own steps (FIPS 204), on top of the Keccak and slot helpers.

Polynomials live in 8-byte slots (coefficient 0 last), one integer or one 2,048-byte string
per polynomial.
"""
from u import *
import params as P

Q = 8380417
TAU = P.TAU
SLOT = 8
POLY = SLOT * 256
HALF = POLY // 2


class Mldsa:
    def __init__(self, p, k, bits):
        self.p, self.k, self.b = p, k, bits

    def be_int(self, x):
        """Big-endian bytes -> integer; the builtin with its flag is bound once (one
        application per use instead of two and a constant)."""
        return ap(self.p.hoist("b2iB", lambda: bi("byteStringToInteger", TRUE)), x)

    def le_int(self, x):
        return ap(self.p.hoist("b2iL", lambda: bi("byteStringToInteger", FALSE)), x)

    def powers(self):
        """(pw, md, on): pw[n] = B^n, md[n] = B^n + 1 and on[n] = 1 + B + .. + B^(n-1) for the
        powers of two n up to 256, B = 2^64. Built from each other at start-up (a square or a
        product each); nothing here is converted from bytes."""
        h = self.p.hoist
        pw, md, on = {}, {}, {}
        sizes = (2, 4, 8, 16, 32, 64, 128, 256)
        pw[1] = h("iP1", lambda: I(1 << 64))
        for n in sizes:
            pw[n] = h(f"iP{n}", lambda n=n: bi("multiplyInteger", pw[n // 2], pw[n // 2]))
        for n in sizes:
            md[n] = h(f"iM{n}", lambda n=n: bi("addInteger", pw[n], 1))
        on[1] = I(1)
        on[2] = h("iO2", lambda: bi("addInteger", pw[1], 1))
        for n in sizes[1:]:
            on[n] = h(f"iO{n}", lambda n=n: bi("multiplyInteger", on[n // 2], md[n // 2]))
        return pw, md, on

    def be_bytes(self, n, x):
        return ap(self.p.hoist(f"i2b{n}", lambda: bi("integerToByteString", TRUE, n)), x)

    # ------------------------------------------------------------ SampleInBall (Algorithm 29)

    def sib_more(self, ctilde, first_pos):
        """A delayed source of further stream bytes for SampleInBall: forcing it gives
        constr 0 [bytes, position to continue at, the next source]. It recomputes SHAKE256(c~)
        on the single-state code, so it costs nothing unless the first block runs out."""
        k = self.k
        take = lambda s: ap(k.swap8_fn(136), ap(k.sl(0, 136), s))
        blocks = self.p.hoist("sibBlocks", lambda: lam(["self", "s"], Constr(0, [
            take(Var("s")), I(0), Delay(ap(Var("self"), Var("self"), k.permute(Var("s"))))])))
        pad = self.p.hoist("sibPad", lambda: bi("appendByteString", bi("consByteString", 0x1F, k.zeros(134 - P.CT)), B("80")))
        block = ap(k.swap8_fn(136), bi("appendByteString", ctilde, pad))
        s1 = k.permute(bi("appendByteString", block, k.zeros(64)))
        return Delay(let(s1, lambda s: Constr(0, [take(s), I(first_pos),
                                                  Delay(ap(blocks, blocks, k.permute(s)))]), "s"))

    def sib_fn(self, start=256 - TAU):
        """first stream bytes -> source of more -> the 2,048-byte string with, per slot,
        bit 0 = coefficient is nonzero and bit 1 = it is -1. (`start` is 217; tests lower it
        to make the loop read several blocks.)"""
        k = self.k
        def build():
            add1 = Var("add1"); mul64 = Var("mul64"); rb = Var("rb"); is_end = Var("isEnd")
            cons = self.p.hoist("consI", lambda: Force(Bi("mkCons")))      # mkCons is polymorphic
            one = lambda x: ap(cons, x, NIL_INT)
            two = lambda x: ap(cons, x, ap(cons, ap(add1, x), NIL_INT))
            wb = lambda s, idx, v: bih("writeBits", s, idx, v)

            def inner_body(go, i, pos, cc):
                nxt_call = Case(Force(Var("nxt")), [lam(["b", "q", "x"],
                                call(Var("outer"), Var("outer"), Var("b"), Var("x"), Var("q"), i, cc))])
                def with_j(j):
                    def with_j64(j64):
                        moved = let(ap(mul64, i), lambda i64: call(
                            go, go, ap(add1, i), ap(add1, pos),
                            wb(wb(cc, if_(bi("readBit", cc, ap(add1, j64)), two(i64), one(i64)), TRUE),
                               one(ap(add1, j64)), ap(rb, i))), "i64")
                        fresh_ = call(go, go, ap(add1, i), ap(add1, pos),
                                    wb(cc, if_(ap(rb, i), two(j64), one(j64)), TRUE))
                        return if_(bi("readBit", cc, j64), moved, fresh_)
                    return if_(bi("lessThanEqualsInteger", j, i),
                               let(ap(mul64, j), with_j64, "j64"),
                               call(go, go, i, ap(add1, pos), cc))
                return if_(ap(is_end, i), cc,
                           if_(ap(Var("atEnd"), pos), nxt_call, let(ap(Var("ix"), pos), with_j, "j")))

            inner = lam(["go", "i", "pos", "cc"], inner_body(Var("go"), Var("i"), Var("pos"), Var("cc")))
            outer = lam(["outer", "buf", "nxt", "pos", "i", "cc"],
                        lets([bi("indexByteString", Var("buf")),
                              bi("lessThanEqualsInteger", bi("lengthOfByteString", Var("buf")))],
                             lambda ix, at_end: let(inner, lambda g: call(g, g, Var("i"), Var("pos"), Var("cc")), "in"),
                             names=["ix", "atEnd"]))
            # sign bit (i - start) of the 8 little-endian sign bytes, readable at bit index i
            signs = bi("shiftByteString",
                       bi("appendByteString", B("00"),
                          bi("appendByteString", self.be_bytes(8, self.le_int(ap(k.sl(0, 8), Var("buf0")))),
                             k.zeros(start // 8))), start % 8)
            body = lets([bi("addInteger", 1), bi("multiplyInteger", 64), bi("readBit", signs),
                         bi("lessThanEqualsInteger", 256)],
                        lambda a, m, r, e: let(outer, lambda o: ap(o, o, Var("buf0"), Var("nxt0"), I(8), I(start),
                                                                   k.zeros(POLY)), "outer"),
                        names=["add1", "mul64", "rb", "isEnd"])
            return lam(["buf0", "nxt0"], body)
        return self.p.hoist(f"sib{start}", build)

    def c_halves(self, cc, cont):
        """cont(lo, hi): the two halves (coefficients 0..127 and 128..255) of -2^13 c as signed
        integers of 128 slots, from the string sib_fn returns (a variable). -2^13 c is what the
        verifier multiplies t1 with."""
        k = self.k
        m0 = k.rep("kBit0", B((1).to_bytes(8, "big")), 128)
        m1 = k.rep("kBit1", B((2).to_bytes(8, "big")), 128)
        def half(off):
            return let(ap(k.sl(off, HALF), cc), lambda part: bi("multiplyInteger", bi(
                "subtractInteger", self.be_int(ap(k.andF, m1, part)), self.be_int(ap(k.andF, m0, part))), 1 << 13), "ch")
        return lets([half(HALF), half(0)], cont, prefix="c")

    # ------------------------------------------------------------ hints (Algorithm 21)

    def hints_fn(self):
        """y (the 84 hint bytes) -> ok -> `ok hbytes` if the encoding is valid, else False.
        hbytes is 1,024 bytes, one per coefficient (polynomial 0 last, coefficient 0 last),
        holding 1 where the hint bit is set. All three checks of HintBitUnpack are kept:
        the counts never decrease and never pass 80, the positions of one polynomial rise
        strictly, and the unused positions are zero."""
        k = self.k
        def build():
            y, ok = Var("y"), Var("ok")
            ix, add1, cons, mul8 = Var("ix"), Var("add1"), Var("cons"), Var("mul8")
            # one polynomial: positions index .. limit-1; shared by the four polynomials
            #   poly index acc count_at off kont  ->  kont limit acc'   (or False)
            # `atEnd` and `bit` are the two builtins a step needs with their constant applied
            limit = Var("lim")
            loop = lam(["go", "idx", "prev", "acc"],
                       if_(ap(Var("atEnd"), Var("idx")),
                           ap(Var("kont"), limit, Var("acc")),
                           let(ap(ix, Var("idx")), lambda yv: if_(
                               bi("lessThanInteger", Var("prev"), yv),
                               call(Var("go"), Var("go"), ap(add1, Var("idx")), yv,
                                    ap(cons, ap(Var("bit"), ap(mul8, yv)), Var("acc"))),
                               FALSE), "yv")))
            run = lets([bi("equalsInteger", limit), bi("addInteger", Var("off"))],
                       lambda at_end, bit: let(loop, lambda g: call(g, g, Var("index"), I(-1), Var("acc0")), "lp"),
                       names=["atEnd", "bit"])
            poly_fn = lam(["index", "acc0", "at", "off", "kont"], App(Lam("lim", if_(
                bi("lessThanEqualsInteger", Var("index"), limit),
                if_(bi("lessThanEqualsInteger", limit, P.OMEGA), run, FALSE), FALSE)), ap(ix, Var("at"))))
            def finish(l3, a3):
                tail_ok = bi("equalsByteString", bi("sliceByteString", l3, P.OMEGA, ap(k.sl(0, P.OMEGA), y)),
                             bi("sliceByteString", l3, P.OMEGA, k.zeros(P.OMEGA)))
                return if_(tail_ok, ap(ok, bi("writeBits", k.zeros(P.NCOEF), a3, TRUE)), FALSE)
            def chain(pf):
                kont = lam(["l", "a"], finish(Var("l"), Var("a")))
                for i in range(P.K - 1, 0, -1):
                    kont = lam(["l", "a"], ap(pf, Var("l"), Var("a"), P.OMEGA + i, 2048 * i, kont))
                return ap(pf, 0, NIL_INT, P.OMEGA, 0, kont)
            body = lets([bi("indexByteString", y), bi("addInteger", 1), Force(Bi("mkCons")), bi("multiplyInteger", 8)],
                        lambda a, b, c, d: let(poly_fn, chain, "pf"), names=["ix", "add1", "cons", "mul8"])
            return lam(["y", "ok"], body)
        return self.p.hoist("hints", build)

    # ------------------------------------------------------------ from w to w1 (slots, no per-coefficient step)

    GAMMA2 = P.GAMMA2
    EMUL = (Q - 1) // P.GAMMA2      # 88, 32: e = floor(EMUL s / q)
    BIAS = Q << 40                    # added per slot before the fold: a multiple of q near 2^63

    def slot_mask(self, name, value):
        return self.k.rep(name, B(value.to_bytes(8, "big")), 256)

    # floor(88 x / q) for x = (w + gamma2) mod q, by a fixed-point fraction with 56 bits:
    # x / q mod 1 = (a/q + b (2^24 mod q)/q + c (2^48 mod q)/q) mod 1 for the three pieces
    # a, b (24 bits) and c (16 bits) of a 64-bit slot value congruent to x. The multipliers are
    # rounded UP, so the computed fraction is never below the true one and exceeds it by less
    # than (2^24 + 2^24 + 2^16 + 135) / 2^56; times 88 that is under 1/q, the distance of
    # 88 x / q from the next integer. (.cb/lab checks every residue against the definition.)
    FN0 = -(-(1 << 56) // Q)
    FN1 = -(-((1 << 56) * ((1 << 24) % Q)) // Q)
    FN2 = -(-((1 << 56) * ((1 << 48) % Q)) // Q)

    def e_fn(self):
        """lo -> mid -> 2,048 bytes whose FIRST byte of every slot is e = floor(88 s / q),
        s = (w + gamma2) mod q, for the polynomial w = lo + X^128 mid folded with X^256 = -1.
        That is ceil(s / gamma2) - 1 (and 0 for s = 0): e >> 1 is HighBits(w) and e & 1 says
        that the low part is positive (Algorithms 36, 37). `lo` and `mid` are integers of 255
        signed slots (what products of half polynomials give); their slots and those of w must
        stay below 2^62.9 in absolute value.

        The fold: mid goes to bytes once (biased), its two halves come back as integers, the
        lower one is put 128 slots up and the upper one subtracted. No division.
        Then three conversions each way: the slots of w as bytes, two masked pieces back; the
        fraction as bytes, its 56 bits back; 88 times that as bytes, e on top."""
        k, b = self.k, self.b
        def build():
            pw, md, on = self.powers()
            h = self.p.hoist
            sub, mul, add = (lambda x, y: bi("subtractInteger", x, y)), (lambda x, y: bi("multiplyInteger", x, y)), \
                            (lambda x, y: bi("addInteger", x, y))
            add_mid = h("kAddMid", lambda: bi("addInteger", mul(on[256], self.BIAS)))
            up = h("kUp128", lambda: bi("multiplyInteger", pw[128]))
            # after the fold every slot carries BIAS + gamma2: the lower 128 lost one BIAS to the
            # subtracted half, the upper 128 got one from the added half
            add_w = h("kAddW", lambda: bi("addInteger", add(
                mul(on[256], self.GAMMA2), mul(on[128], 2 * self.BIAS))))
            m_b = self.slot_mask("kMb", 0xFFFFFF << 24)
            m_c = self.slot_mask("kMc", 0xFFFF << 48)
            m_f = self.slot_mask("kMf", (1 << 56) - 1)
            lo, mid = Var("lo"), Var("mid")
            def with_mid(mb):
                w = ap(add_w, sub(add(lo, ap(up, self.be_int(ap(k.sl(HALF, HALF), mb)))),
                                  self.be_int(ap(k.sl(0, HALF), mb))))
                return let(w, with_w, "w")
            def with_w(w):
                def with_bytes(wb):
                    # the middle and top pieces, each moved down to the bottom of its slot by
                    # cutting the string short (the cut bytes are zero under the mask)
                    midp = self.be_int(ap(k.andF, m_b, ap(k.sl(0, POLY - 3), wb)))
                    top = self.be_int(ap(k.andF, m_c, ap(k.sl(0, POLY - 6), wb)))
                    # a N0 + b N1 + c N2 per slot, written with w = a + 2^24 b + 2^48 c
                    frac = add(add(mul(w, self.FN0), mul(midp, self.FN1 - (self.FN0 << 24))),
                               mul(top, self.FN2 - (self.FN0 << 48)))
                    f56 = self.be_int(ap(k.andF, m_f, ap(k.sl(8, POLY), self.be_bytes(POLY + 8, frac))))
                    return self.be_bytes(POLY, mul(f56, self.EMUL))
                return let(self.be_bytes(POLY, w), with_bytes, "wb")
            return lam(["lo", "mid"], let(self.be_bytes(POLY, ap(add_mid, mid)), with_mid, "mb"))
        return self.p.hoist("eFn", build)

    def compact8_fn(self, n, low=7):
        """8n bytes -> one byte of each 8-byte slot, n bytes (n a power of two): the byte
        `low` places above the last one of the slot (7 = the first byte)."""
        k, b = self.k, self.b
        stages = n.bit_length() - 1
        assert 1 << stages == n
        def build():
            total = 8 * n
            def mask(width):            # `width` bytes kept at offset `low` from the low end of every 8*width
                unit = bytes(7 * width - low) + b"\xff" * width + bytes(low)
                return b.const(unit * (total // len(unit)))
            t = ap(k.andF, mask(1), Var("x"))
            for kk in range(stages):
                t = ap(b.or_down_fn(), 7 << kk, t)
                if kk % 3 == 2 or kk == stages - 1:
                    t = ap(k.andF, mask(2 << kk), t)
            return lam("x", bi("sliceByteString", total - low - n, n, t))
        return self.p.hoist(f"compact8_{n}", build)

    def w1_fn(self):
        if P.SET == "44":
            return self.w1_fn44()
        return self.w1_fn16()

    def w1_fn16(self):
        """ML-DSA-65: e (K * 256 bytes, one per coefficient, polynomial 0 last) -> h (the same layout, 0 or 1) ->
        w1Encode of UseHint (K * 128 bytes, FIPS 204 order). m = 16: r1 = e >> 1, UseHint adds 1 (hint set, low part
        positive: e odd) or 15 (hint set, e even), and mod 16 is the low nibble; then 8-bit lanes -> 4-bit fields
        by the same halving stages as the 6-bit packing of ML-DSA-44, on a string padded to a power of two."""
        k, b = self.k, self.b
        def build():
            n = P.NCOEF
            n2 = P.pow2ceil(n)
            out = n // 2
            e, h = Var("e"), Var("h")
            fill = lambda v: k.fill(n, v)
            kb = ap(k.andF, fill(0x0F), b.shift_bits(e, -1))
            def with_hnf(hnf):
                d = ap(k.orF, h, ap(k.orF, b.shift_bits(hnf, 1), ap(k.orF, b.shift_bits(hnf, 2), b.shift_bits(hnf, 3))))
                x = self.be_bytes(n, bi("addInteger", self.be_int(kb), self.be_int(d)))
                t = ap(k.andF, fill(0x0F), x)
                if n2 > n:
                    t = bi("appendByteString", k.zeros(n2 - n), t)
                stage_b = self.p.hoist("w1Stage", lambda: lam(["m", "d", "y"], let(
                    ap(k.andF, Var("m"), Var("y")), lambda up: ap(
                        k.orF, ap(k.xorF, Var("y"), up),
                        ap(k.sl(0, n2), bi("appendByteString", bi("replicateByte", Var("d"), 0), up))), "up")))
                for kk in range(n2.bit_length() - 1):
                    period = 16 << kk
                    v = ((1 << (4 << kk)) - 1) << (8 << kk)
                    unit = v.to_bytes(period // 8, "big")
                    m = b.const(unit * (n2 // len(unit)))
                    d = 4 << kk
                    if d % 8 == 0:
                        t = ap(stage_b, m, d // 8, t)
                    else:
                        t = let(t, lambda y, m=m, d=d: let(ap(k.andF, m, y), lambda up: ap(
                            k.orF, ap(k.xorF, y, up), b.shift_bits(up, -d)), "up"), "pk")
                packed = bi("sliceByteString", n2 - out, out, t)
                return bi("integerToByteString", FALSE, out, self.be_int(packed))
            return lam(["e", "h"], let(ap(k.andF, h, bi("complementByteString", e)), with_hnf, "hnf"))
        return self.p.hoist("w1Fn", build)

    def w1_fn44(self):
        """e (1,024 bytes, one per coefficient, polynomial 0 last) -> h (the same layout, 0 or 1)
        -> w1Encode of UseHint (768 bytes, as FIPS 204 orders them)."""
        k, b = self.k, self.b
        def build():
            n = 1024
            e, h = Var("e"), Var("h")
            fill = lambda v: k.fill(n, v)
            ones8 = self.p.hoist("kOnes8", lambda: bi("divideInteger", bi("subtractInteger", self.powers()[0][128], 1), 255))
            kb = ap(k.andF, fill(0x3F), b.shift_bits(e, -1))
            def with_hnf(hnf):
                d = ap(k.orF, h, ap(k.orF, b.shift_bits(hnf, 1), ap(k.orF, b.shift_bits(hnf, 3), b.shift_bits(hnf, 5))))
                return let(bi("addInteger", self.be_int(kb), self.be_int(d)), with_x, "x")
            def with_x(x):
                over = self.be_bytes(n, bi("addInteger", x, bi("multiplyInteger", ones8, 84)))
                g = self.be_int(ap(k.andF, fill(1), b.shift_bits(over, -7)))
                t = self.be_bytes(n, bi("subtractInteger", x, bi("multiplyInteger", g, 44)))
                # 8-bit lanes -> 6-bit fields: the upper half of every block moves down by 2 * 2^k bits
                stage_b = self.p.hoist("w1Stage", lambda: lam(["m", "d", "y"], let(
                    ap(k.andF, Var("m"), Var("y")), lambda up: ap(
                        k.orF, ap(k.xorF, Var("y"), up),
                        ap(k.sl(0, n), bi("appendByteString", bi("replicateByte", Var("d"), 0), up))), "up")))
                for kk in range(10):
                    period = 16 << kk
                    v = ((1 << (6 << kk)) - 1) << (8 << kk)
                    unit = v.to_bytes(period // 8, "big")
                    m = b.const(unit * (n // len(unit)))
                    d = 2 << kk
                    if d % 8 == 0:
                        t = ap(stage_b, m, d // 8, t)
                    else:
                        t = let(t, lambda y, m=m, d=d: let(ap(k.andF, m, y), lambda up: ap(
                            k.orF, ap(k.xorF, y, up), b.shift_bits(up, -d)), "up"), "pk")
                packed = bi("sliceByteString", n - 768, 768, t)
                return bi("integerToByteString", FALSE, 768, self.be_int(packed))
            return lam(["e", "h"], let(ap(k.andF, h, bi("complementByteString", e)), with_hnf, "hnf"))
        return self.p.hoist("w1Fn", build)

    # ------------------------------------------------------------ packed fields -> slots

    GAMMA1 = P.GAMMA1
    BETA = P.BETA

    def rev(self, n, x):
        """Byte reversal of an n-byte string (little-endian packing -> one big-endian number)."""
        return self.be_bytes(n, self.le_int(x))

    def spread_fn(self, field_bits, nfields, group):
        """A big-endian string of `nfields` packed fields of `field_bits` bits (field 0 at the
        low end) -> 8 * nfields bytes with one field per slot. Doubling stages
        x <- x | x << (64 - field_bits) * 2^k; a mask after every `group` stages (as many as
        the copies can go without one landing on a kept field)."""
        k, b = self.k, self.b
        top = nfields.bit_length() - 1
        assert 1 << top == nfields
        packed, total = field_bits * nfields // 8, 8 * nfields
        def build():
            t = bi("appendByteString", k.zeros(total - packed), Var("x"))
            for lvl in range(top - 1, -1, -1):
                dist = (64 - field_bits) << lvl
                if dist % 8 == 0:
                    t = ap(b.or_up_fn(), dist // 8, t)
                else:
                    t = let(t, lambda v, d=dist: ap(k.orF, v, b.shift_bits(v, d)), "f")
                if (top - lvl) % group == 0 or lvl == 0:
                    unit = ((1 << (field_bits << lvl)) - 1).to_bytes(8 << lvl, "big")
                    t = ap(k.andF, b.const(unit * (total // len(unit))), t)
            return lam("x", t)
        return self.p.hoist(f"spread{field_bits}_{nfields}", build)

    def z_slots(self, zbytes):
        """The 2,304 packed bytes of z (a variable) -> 8,192 bytes: gamma1 - z_s[j] in slot j of
        polynomial s, polynomial 0 last."""
        if P.SET == "44":
            parts = [self.rev(576, bi("sliceByteString", 576 * s_, 576, zbytes)) for s_ in (3, 2, 1, 0)]
            return ap(self.spread_fn(18, 1024, 1), self.k.cat(*parts))
        return self.slots_split(zbytes, P.ZBITS, P.L, 1)

    def t1_slots(self, tbytes):
        """The 1,280 packed bytes of t1 (a variable) -> 8,192 bytes, polynomial 0 last."""
        if P.SET == "44":
            parts = [self.rev(320, bi("sliceByteString", 320 * s_, 320, tbytes)) for s_ in (3, 2, 1, 0)]
            return ap(self.spread_fn(10, 1024, 2), self.k.cat(*parts))
        return self.slots_split(tbytes, 10, P.K, 2)

    def slots_split(self, packed, bits, npoly, group):
        """npoly packed polynomials of `bits`-bit fields (a variable) -> 2,048 bytes of slots per polynomial,
        polynomial 0 last. spread_fn needs a power of two of fields: polynomials 4 .. npoly-1 (1 or 2 of them for
        ML-DSA-65) go through one spread, polynomials 0 .. 3 through another."""
        plen = 32 * bits
        top = npoly - 4
        assert top in (1, 2, 4)
        def part(first, g):
            parts = [self.rev(plen, bi("sliceByteString", plen * s_, plen, packed)) for s_ in range(first + g - 1, first - 1, -1)]
            return ap(self.spread_fn(bits, 256 * g, group), self.k.cat(*parts))
        return bi("appendByteString", part(4, top), part(0, 4))

    def z_ok_fn(self):
        """slot integer of x = gamma1 - z (half a polynomial, 128 slots) -> bool: |z| < gamma1 -
        beta for every coefficient, i.e. 79 <= x <= 262065. x + 78 has bit 18 clear iff
        x <= 262065, and x + 2^18 - 79 has bit 18 set iff x >= 79; both sums sit in one slot,
        24 bits apart."""
        k = self.k
        def build():
            lo, hi = self.BETA, (1 << P.ZBITS) - self.BETA - 1
            add = self.p.hoist("kZadd", lambda: bi("addInteger", bi("multiplyInteger", self.powers()[2][128], lo + (hi << 24))))
            pick = k.rep("kZpick", B(((1 << P.ZBITS) + (1 << (P.ZBITS + 24))).to_bytes(8, "big")), 128)
            want = k.rep("kZwant", B((1 << (P.ZBITS + 24)).to_bytes(8, "big")), 128)
            t = ap(add, bi("multiplyInteger", Var("x"), 1 + (1 << 24)))
            return lam("x", bi("equalsByteString", ap(k.andF, pick, self.be_bytes(HALF, t)), want))
        return self.p.hoist("zOk", build)
