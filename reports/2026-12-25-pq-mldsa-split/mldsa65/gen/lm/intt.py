"""The inverse NTT of one polynomial of A-hat as a group convolution.

FIPS 204 stores A-hat at index i for the root psi^e, e = 2 bitrev8(i) + 1. The odd e are the
group {+-5^t} = Z2 x Z128, and for odd j the inverse transform a_j = 1/256 sum_e A(e) psi^(-ej)
is a convolution over that group: per sign character, a cyclic convolution of length 128 of the
input in "log order" with a constant kernel. The even j are the components of the same
convolution modulo T^n + 1, n = 32, 16, ..., 1. So the transform is:

  fold the input by halves (sums go on, differences are that level's input);
  one negacyclic product with a constant kernel per level, n = 64, 32, ..., 1, per character;
  add / subtract the two characters.

Sizes halve, so the whole transform is a handful of small multiplications. The output is in
"log order" too (see `out_slot_of`); a fixed permutation and some sign flips turn it into the
coefficients. Nothing here depends on the data except through +, -, * and division by powers of
the slot base, so no value is ever isolated. Slots are 64 bits; values stay below 2^55.

The plain model of the same arithmetic is in .cb/lab/rader_model.py (not part of the patch);
the tables below repeat its definitions.
"""
from u import *

Q, ZETA = 8380417, 1753
inv = lambda x: pow(x, Q - 2, Q)
BIAS_N, BIAS_R = Q << 30, Q << 31

# Where the pieces of the output sit inside a half of 128 slots: level l = 0..6 has 64 >> l slots,
# "level 7" is the single last value. Any order of the pieces and either order of the two halves
# is correct (the output permutation is derived from them); this is the plain one.
ORDER = (0, 1, 2, 3, 4, 5, 6, 7)
FIRST_HALF = 0
SIZE = [64, 32, 16, 8, 4, 2, 1, 1]
OUT_OFF = {}
_o = 0
for _l in ORDER:
    OUT_OFF[_l] = _o
    _o += SIZE[_l]
assert _o == 128
HALF_OFF = {FIRST_HALF: 0, 1 - FIRST_HALF: 128}


def brv8(i):
    return int(f"{i:08b}"[::-1], 2)


def in_index(s, t):
    """The FIPS index whose value goes to input slot 128 s + t: its exponent is (-1)^s 5^(-t)."""
    e = (pow(5, (-t) % 128, 512) * (1 if s == 0 else -1)) % 512
    return brv8((e - 1) // 2)


def _kappa(v, sigma, tau):
    return pow(ZETA, (-(1 << v) * (1 if sigma == 0 else -1) * pow(5, tau % 128, 512)) % 512, Q)


def _kernel(chi):
    out = []
    for tau in range(128):
        acc = 0
        for v in range(7):
            acc += inv(512 << (v + 1)) * (_kappa(v, 0, tau) + chi * _kappa(v, 1, tau))
        acc += inv(512 * 128) * (_kappa(7, 0, tau) + chi * _kappa(7, 1, tau) + 1 + chi)
        out.append(acc % Q)
    return out


def level_kernels(chi):
    """([KD_0 .. KD_6], KS): KD_l has 64 >> l entries."""
    out, x = [], _kernel(chi)
    for l in range(7):
        half = 64 >> l
        out.append([(x[u] - x[u + half]) % Q for u in range(half)])
        x = [(x[u] + x[u + half]) % Q for u in range(half)]
    return out, x[0]


def out_slot_of(j):
    """Coefficient j -> (output slot, True if the slot holds -a_j)."""
    if j == 0:
        return HALF_OFF[0] + OUT_OFF[7], False
    if j == 128:
        return HALF_OFF[1] + OUT_OFF[7], False
    for neg in (False, True):
        jj = j + 256 if neg else j
        l = (jj & -jj).bit_length() - 1
        for sp in (0, 1):
            g = ((jj >> l) if sp == 0 else -(jj >> l)) % (512 >> l)
            for tp in range(64 >> l):
                if pow(5, tp, 512 >> l) == g:
                    return HALF_OFF[sp] + OUT_OFF[l] + tp, neg
    raise AssertionError(j)


class Intt:
    def __init__(self, p, k, m):
        """`m` is the mldsa.Mldsa instance on the same prelude (be_int, be_bytes, ...)."""
        self.p, self.k, self.m = p, k, m

    def consts(self):
        """Powers of the slot base, moduli B^n + 1 and the all-ones integers (mldsa.powers)."""
        return self.m.powers()

    def kernel_ints(self, chi):
        """The kernels of one character as integers ([KD_0 .. KD_6], KS). All 254 values of both
        characters are written into the script once, 3 bytes each, and spread into 8-byte slots
        at start-up; kernel l of character c is then a slice of that string read as a number."""
        m = self.m
        def table():
            vals = []
            for c in (1, -1):
                kd, ks = level_kernels(c)
                for l in range(7):
                    vals += kd[l]
                vals.append(ks)
            packed = sum(v << (24 * i) for i, v in enumerate(vals)).to_bytes(768, "big")
            return ap(m.spread_fn(24, 256, 1), B(packed))
        tab = self.p.hoist("iKtab", table)
        base = 0 if chi == 1 else 128
        tag = "p" if chi == 1 else "m"
        def kern(off, n):
            return m.be_int(bi("sliceByteString", 2048 - 8 * (base + off + n), 8 * n, tab))
        tab_off = [0, 64, 96, 112, 120, 124, 126]
        ints = [self.p.hoist(f"iK{tag}{l}", lambda l=l: kern(tab_off[l], 64 >> l)) for l in range(7)]
        return ints, self.p.hoist(f"iK{tag}7", lambda: kern(127, 1))

    def kernel_bundle(self, chi):
        """constr 0 [k0 .. k6, ks] for one character: every kernel already applied to
        multiplyInteger, so a product with it is one application."""
        ints, ks = self.kernel_ints(chi)
        tag = "p" if chi == 1 else "m"
        return self.p.hoist(f"iKB{tag}", lambda: Constr(0, [bi("multiplyInteger", x) for x in ints + [ks]]))

    def cascade_fn(self):
        """g0 g1 (the two 64-slot halves of one character's input) and its kernel bundle  ->
        constr 0 [H, L]: H holds the level outputs side by side in the order ORDER with the
        slot of the last value left empty, L is the last value.

        Level l works modulo B^n + 1, n = 64 >> l. Its input is the difference of the two
        halves of what is left; that difference is never formed below the top level: with
        s = lo + hi B^n, the product s K is congruent to (lo - hi) K modulo B^n + 1, and
        s mod (B^n - 1) is lo + hi, the next level's input. Every slot of s K stays below
        128 q^2 < BIAS_N in absolute value, so the biased residue has all slots positive and
        the modInteger returns it slot by slot."""
        def build():
            pw, md, on = self.consts()
            h = self.p.hoist
            mul = lambda a, b: bi("multiplyInteger", a, b)
            mod = lambda a, b: bi("modInteger", a, b)
            # addInteger and multiplyInteger with their constant already applied
            add_bias = {n: h(f"iAb{n}", lambda n=n: bi("addInteger", mul(on[n], BIAS_N) if n > 1 else I(BIAS_N)))
                        for n in (64, 32, 16, 8, 4, 2, 1)}
            shift = {n: h(f"iSh{n}", lambda n=n: bi("multiplyInteger", pw[n])) for n in (2, 4, 8, 16, 32, 64)}
            plus1 = {n: md[n] for n in (64, 32, 16, 8, 4, 2)}
            plus1[1] = on[2]                                               # B + 1
            minus1 = {n: h(f"iN{n}", lambda n=n: bi("subtractInteger", pw[n], 1)) for n in (32, 16, 8, 4, 2)}
            minus1[1] = I((1 << 64) - 1)
            g0, g1 = Var("g0"), Var("g1")
            kn = [Var(f"k{i}") for i in range(7)] + [Var("ks")]

            def out(l, s):                    # level l from s (for l = 0: from the difference itself)
                n = 64 >> l
                return mod(ap(add_bias[n], ap(kn[l], s)), plus1[n])

            def body(ss):                     # ss[l] for l = 1 .. 6: what is left before level l
                o = {0: out(0, bi("subtractInteger", g0, g1))}
                for l in range(1, 7):
                    o[l] = out(l, ss[l])
                acc, gap = None, 0
                for l in reversed(ORDER):
                    if l == 7:
                        gap += 1
                        continue
                    if acc is None:               # the topmost piece (an empty slot above it needs nothing)
                        acc = o[l]
                    else:
                        acc = bi("addInteger", ap(shift[SIZE[l] + gap], acc), o[l])
                    gap = 0
                assert gap == 0
                last = ap(kn[7], mod(ss[6], minus1[1]))
                return Constr(0, [acc, last])

            def chain(l, ss):
                if l == 7:
                    return body(ss)
                value = bi("addInteger", g0, g1) if l == 1 else mod(ss[l - 1], minus1[64 >> (l - 1)])
                return let(value, lambda v: chain(l + 1, {**ss, l: v}), "s")

            return lam(["g0", "g1", "kb"], Case(Var("kb"), [lam([f"k{i}" for i in range(7)] + ["ks"], chain(1, {}))]))
        return self.p.hoist("iCascade", build)

    def core_fn(self):
        """x: 2,048 bytes, input slot 128 s + t in bytes [8 (128 s + t), +8), little-endian,
        values below q  ->  2,048 bytes of big-endian slots (slot 0 last), values below 2^55,
        slot `out_slot_of(j)` congruent to +-a_j."""
        k, m = self.k, self.m
        def build():
            pw, md, on = self.consts()
            h = self.p.hoist
            add = lambda a, b: bi("addInteger", a, b)
            sub = lambda a, b: bi("subtractInteger", a, b)
            mul = lambda a, b: bi("multiplyInteger", a, b)
            add_q = h("iAq", lambda: bi("addInteger", mul(on[64], Q)))
            x = Var("x")
            piece = lambda s, hh: m.le_int(ap(k.sl(512 * (2 * s + hh), 512), x))
            names = [f"e{s}{hh}" for s in range(2) for hh in range(2)]
            e = [[Var(f"e{s}{hh}") for hh in range(2)] for s in range(2)]
            casc = self.cascade_fn()
            plus = call(casc, add(e[0][0], e[1][0]), add(e[0][1], e[1][1]), self.kernel_bundle(1))
            minus = call(casc, ap(add_q, sub(e[0][0], e[1][0])), ap(add_q, sub(e[0][1], e[1][1])), self.kernel_bundle(-1))

            def power(n):                                   # B^n from the powers of two
                t = None
                for b_ in (64, 32, 16, 8, 4, 2, 1):
                    if n & b_:
                        t = pw[b_] if t is None else mul(t, pw[b_])
                return t
            p_last = h("iPlast", lambda: power(OUT_OFF[7]))
            put_last = h("iShL", lambda: bi("multiplyInteger", p_last))
            add_rest = h("iAr", lambda: bi("addInteger", mul(sub(on[128], p_last), BIAS_R)))
            hp, hm, lp, lm = Var("hp"), Var("hm"), Var("lp"), Var("lm")
            # the two characters are added and subtracted as whole integers, then the last
            # values go into their slot: the plus one to sign 0, the minus one to sign 1
            h0 = add(add(hp, hm), ap(put_last, lp))
            h1 = add(ap(add_rest, sub(hp, hm)), ap(put_last, lm))
            halves = {0: h0, 1: h1}
            out = bi("appendByteString", m.be_bytes(1024, halves[1 - FIRST_HALF]),
                     m.be_bytes(1024, halves[FIRST_HALF]))
            body = Case(plus, [lam(["hp", "lp"], Case(minus, [lam(["hm", "lm"], out)]))])
            return lam("x", Case(Constr(0, [piece(s, hh) for s in range(2) for hh in range(2)]), [lam(names, body)]))
        return self.p.hoist("iCore", build)
