"""Straight-line program builder (bindings and checks) and SIMD arithmetic on fixed-width
cells, used by every part of the FN-DSA-512 verifier.

A cell string holds n cells of w bytes, cell c at byte offset (n - 1 - c) w, so that as a
big-endian integer it is sum_c x_c 2^(8 w c) ("slot layout"). Values are unsigned unless a
step says otherwise.
"""
from uplcb import *

Q = 12289


class Prog:
    def __init__(self):
        self.steps = []
        self.names = set()

    def bind(self, name, term):
        assert name not in self.names, name
        assert not (name[0] == "m" and name[1:].isdigit()), name
        self.names.add(name)
        self.steps.append(("b", name, term))
        return name

    def check(self, cond):
        """Continue when cond (a Bool term) is True; fail the script otherwise."""
        self.steps.append(("c", None, cond))

    def build(self, final):
        t = final
        for kind, name, term in reversed(self.steps):
            t = let(name, term, t) if kind == "b" else iff(term, t, ERROR)
        return t


def doubled(p, name, pattern, copies):
    """Bind name to the byte pattern repeated copies (a power of two) times."""
    t = BS(pattern)
    c = 1
    while c < copies:
        t = let(name + "D", t, cat(name + "D", name + "D"))
        c *= 2
    assert c == copies
    return p.bind(name, t)


class Cells:
    """Helpers for n cells of w bytes; ones/onesI name the all-ones-cells string/integer."""

    def __init__(self, p, pre, n, w):
        self.p, self.pre, self.n, self.w, self.L = p, pre, n, w, n * w
        self.ones = doubled(p, pre + "One", bytes(w - 1) + b"\x01", n)
        self.onesI = p.bind(pre + "OneI", b2i(self.ones))
        self.lo = {}

    def lo_mask(self, k):
        """Cells with their low k bits set."""
        if k not in self.lo:
            self.lo[k] = self.p.bind(f"{self.pre}Lo{k}", i2b(I(self.L), mul(self.onesI, I((1 << k) - 1))))
        return self.lo[k]

    def hi(self, name, xb, k, top):
        """Cells x >> k (cells of x below 2^top)."""
        return self.p.bind(name, andt(shl(xb, I(-k)), self.lo_mask(top - k)))

    def const(self, v):
        return mul(self.onesI, I(v))


def _best_fold(bound):
    best = None
    for k in range(12, 30):
        ck = pow(2, k, Q)
        nb = ((bound - 1) >> k) * ck + (1 << k)
        if best is None or nb < best[0]:
            best = (nb, k, ck)
    return best


def reduce_plan(bound, full):
    """Fold points (k, 2^k mod q) to bring cells below 2^24, then Barrett at 24; full adds the
    final conditional subtraction."""
    plan = []
    while bound > 1 << 24:
        nb, k, ck = _best_fold(bound)
        assert nb < bound
        plan.append((k, ck, bound))
        bound = nb
    return plan, bound


def reduce_q(cl, pre, xi, xb, bound, top, full):
    """Reduce every cell mod q. xi/xb: the integer and bytes of the cells (all < bound, cells
    of top bits). Returns (int name, bytes name), cells in [0, q) when full, else [0, 2q)."""
    p = cl.p
    plan, b = reduce_plan(bound, full)
    cur_i, cur_b, ctop = xi, xb, top
    for n, (k, ck, bd) in enumerate(plan):
        h = cl.hi(f"{pre}h{n}", cur_b, k, ctop)
        cur_i = p.bind(f"{pre}i{n}", sub(cur_i, mul(b2i(h), I((1 << k) - ck))))
        cur_b = p.bind(f"{pre}b{n}", i2b(I(cl.L), cur_i))
        nb = ((bd - 1) >> k) * ck + (1 << k)
        ctop = (nb - 1).bit_length()
    assert ctop <= 24
    M = (1 << 24) // Q
    assert (((1 << 24) - 1) * M).bit_length() <= 8 * cl.w
    ym = p.bind(pre + "ym", i2b(I(cl.L), mul(cur_i, I(M))))
    qe = cl.hi(pre + "qe", ym, 24, 8 * cl.w)
    r_i = p.bind(pre + "ri", sub(cur_i, mul(b2i(qe), I(Q))))
    if not full:
        return r_i, p.bind(pre + "rb", i2b(I(cl.L), r_i))
    t = p.bind(pre + "t", i2b(I(cl.L), add(r_i, cl.const((1 << 15) - Q))))
    f = p.bind(pre + "f", andt(shl(t, I(-15)), cl.ones))
    o_i = p.bind(pre + "oi", sub(r_i, mul(b2i(f), I(Q))))
    return o_i, p.bind(pre + "ob", i2b(I(cl.L), o_i))


def barrett_ok(top):
    """Exhaustive check of the Barrett step for cells below 2^24 (r in [0, 2q))."""
    M = (1 << 24) // Q
    for y in range(0, 1 << top):
        r = y - ((y * M) >> 24) * Q
        if not 0 <= r < 2 * Q:
            return False
    return True
