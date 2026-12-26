"""From the 16 sample streams of ExpandA to the polynomials of A in coefficient form.

  samples (3 bytes each, stream order)            16 x 768 bytes
    -> fixed permutation into "log order"          (perm.py, or any `permute(src, cell, copies)`)
    -> 8-byte slots                                16 x 2,048 bytes
    -> inverse transform core (intt.py)            16 x 2,048 bytes, values below 2^55
    -> fixed permutation into coefficient order
    -> sign flips (xor) and one fold 2^33 = 7167 (mod q)
    -> 32 integers with 128 slots (two halves per polynomial), values below 2^35.2, congruent
       to the coefficients of A
"""
from u import *
import intt as IN
import params as P

Q = 8380417
NEG_BITS = 55
FOLD = (1 << 33) - 7167


def out_perm():
    """src[c] for the output permutation on 8-byte cells counted from the start of a block:
    cell c of the result holds coefficient 255 - c; `neg[c]` says it arrives negated."""
    src, neg = [], []
    for c in range(256):
        slot, n = IN.out_slot_of(255 - c)
        src.append(255 - slot)
        neg.append(n)
    return src, neg


def in_perm():
    """src[128 s + t] for the input permutation on 3-byte cells (stream order -> log order)."""
    return [IN.in_index(s, t) for s in range(2) for t in range(128)]


class Az:
    def __init__(self, p, k, bits, m, it, permute):
        """`permute(src, cell, copies)` returns a UPLC function string -> string;
        `permute(src, cell, copies, flags)` returns that and a term for one block of cells of
        ff where `flags` is set (perm.perm_and_flags)."""
        self.p, self.k, self.b, self.m, self.it, self.permute = p, k, bits, m, it, permute

    def spread_fn(self):
        """4 x 2,048 bytes with 768 sample bytes at the start of each block -> one sample per
        8-byte slot (bytes b0 b1 b2&7f then five zeros). Four polynomials at a time: the masks
        are a quarter as long as for all sixteen, and building them is what they cost."""
        k, b = self.k, self.b
        total = P.L * 2048
        def build():
            t = Var("x")
            for lvl in range(7, -1, -1):
                unit = (b"\xff\xff\x7f" if lvl == 0 else b"\xff" * (3 << lvl)) + bytes(5 << lvl)
                mask = b.const(unit * (total // len(unit)))
                t = ap(k.andF, mask, ap(b.or_down_fn(), 5 << lvl, t))
            return lam("x", t)
        return self.p.hoist("azSpread", build)

    def a_ints(self, samples, cont):
        """samples: a variable, 16 x 768 bytes (stream n at 768 n), all values below q.
        cont(row) -> term. `row(ro, body)` is the term that takes the row of A whose four
        polynomials start at byte `ro` (a term; 8,192 bytes per row), fixes the signs, folds,
        and hands `body` the eight slot integers of the row: for polynomial j = 0..3 of the
        row, the lower half (coefficients 0..127) and then the upper half. The row is
        handled as one 8,192-byte string, so the masks are a quarter as long as for all 16."""
        k, b, m = self.k, self.b, self.m
        src_out, neg = out_perm()
        cop = P.pow2ceil(P.NA)                 # 16, 32 blocks: the networks need a power of two
        pin = self.permute(in_perm(), 3, cop)
        # which cells arrive negated has no pattern: the 256 flags ride in the control bits of
        # the output permutation and come back as cells of ff
        # the output network runs on at most 16 blocks at a time: a builtin's bytestring argument is bounded to
        # 65,536 bytes (van Rossem semantics on), and a stage on 32 blocks of 2,048 bytes would pass more
        pout, negcells = self.permute(src_out, 8, min(cop, 16), neg)
        core = self.it.core_fn()
        h = self.p.hoist
        neg1 = h("azNeg1", lambda: negcells)
        if P.L == 4:
            flip = h("azFlip", lambda: ap(k.xorF, k.doubles(
                ap(k.andF, m.slot_mask("kM55", (1 << NEG_BITS) - 1), neg1), 2)))
        else:
            flip = h("azFlip", lambda: ap(k.xorF, k.rep("azNegRow",
                ap(k.andF, m.slot_mask("kM55", (1 << NEG_BITS) - 1), neg1), P.L)))
        cfix = (-((1 << NEG_BITS) - 1)) % Q
        m01 = k.rep("kM01", B((1).to_bytes(8, "big")), 128)
        negfix = [h(f"azNegFix{i}", lambda i=i: bi("addInteger", bi("multiplyInteger", cfix, m.be_int(
            ap(k.andF, m01, ap(k.sl(1024 * i, 1024), neg1)))))) for i in range(2)]      # 0: upper half
        times_fold = h("azFold", lambda: bi("multiplyInteger", FOLD))
        top = h("azTop", lambda: ap(k.andF, k.rep("azTopM", B(((1 << 31) - 1).to_bytes(8, "big")), P.L * 256)))
        # one half of a polynomial from its 1,024 bytes `xs` and the same bytes moved down 33
        # bits `hs`; fix = the constant that undoes the offset of the sign flips (applied to
        # addInteger)
        fold = h("azFoldFn", lambda: lam(["xs", "hs", "fix"], ap(Var("fix"), bi(
            "subtractInteger", m.be_int(Var("xs")), ap(times_fold, m.be_int(Var("hs")))))))

        def with_log(lg):
            # four polynomials (a row of A) from sample offset `o` on: gaps, slots, transform
            def quarter(o):
                gapped = k.cat(*[bi("appendByteString", bih("sliceByteString", bi("addInteger", o, 768 * j), 768, lg),
                                    k.zeros(1280)) for j in range(P.L)])
                return let(ap(self.spread_fn(), gapped), lambda sl: k.cat(*[
                    ap(core, bih("sliceByteString", 2048 * j, 2048, sl)) for j in range(P.L)]), "sl")
            allrows = lambda qf: k.cat(*[ap(qf, 768 * P.L * r) for r in range(P.K)])
            if cop > P.NA:
                allrows_p = lambda qf: bi("appendByteString", allrows(qf), k.zeros(2048 * (cop - P.NA)))
            else:
                allrows_p = allrows
            if cop <= 16:
                outf = lambda qf: ap(pout, allrows_p(qf))
            else:
                half = 16 * 2048
                outf = lambda qf: let(allrows_p(qf), lambda full: bi(
                    "appendByteString", ap(pout, bi("sliceByteString", 0, half, full)),
                    ap(pout, bi("sliceByteString", half, half, full))), "full")
            return let(lam("o", quarter(Var("o"))), lambda qf: let(
                outf(qf), with_out, "out"), "qf")

        def with_out(out):
            def row(ro, body):
                def with_nat(nat):
                    def with_hb(hb):
                        part = lambda off, fix: call(fold, ap(k.sl(off, 1024), nat), ap(k.sl(off, 1024), hb), fix)
                        if P.SET != "44":
                            part1 = part
                            part = lambda off, fix: ap(self.fold2(), part1(off, fix))
                        return body([part(2048 * j + 1024 * (1 - half), negfix[1 - half])
                                     for j in range(P.L) for half in range(2)])
                    return let(ap(top, b.shift_bits(nat, -33)), with_hb, "hb")
                return let(ap(flip, bih("sliceByteString", ro, 2048 * P.L, out)), with_nat, "nat")
            return cont(row)

        if cop > P.NA:
            samples = bi("appendByteString", samples, k.zeros(768 * (cop - P.NA)))
        return let(ap(pin, samples), with_log, "lg")

    def fold2(self):
        """ML-DSA-65 only: a second fold, 2^23 = 8191 (mod q), of a half polynomial's slot integer (values below
        2^35.3, from the first fold) to values below 2^25.6. With gamma1 = 2^19 and l = 5 the slots of
        sum_j (a_j0 + a_j1)(z_j0 + z_j1) would otherwise reach 2^36.2 * 2^20 * 128 * 5 = 2^65.5; after it they stay
        below 2^26.6 * 2^20 * 128 * 5 = 2^56, under the 2^62.9 that e_fn needs."""
        k, m = self.k, self.m
        def build():
            lo = k.rep("kM23h", B(((1 << 23) - 1).to_bytes(8, "big")), 128)
            hi = k.rep("kM13h", B(((1 << 13) - 1).to_bytes(8, "big")), 128)
            return lam("v", let(m.be_bytes(1024, Var("v")), lambda vb: bi(
                "addInteger", m.be_int(ap(k.andF, lo, vb)),
                bi("multiplyInteger", 8191, m.be_int(ap(k.andF, hi, bi("shiftByteString", vb, -23))))), "vb"))
        return self.p.hoist("azFold2", build)
