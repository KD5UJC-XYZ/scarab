"""Bit-level plumbing on byte strings: constants built at start-up, shifts, delta swaps.

Conventions. A string is read as one big-endian number; "position" means the bit position
counted from the least significant bit (the LAST bit of the string). The bitwise builtins
line their arguments up at the FIRST byte: with padding False the result has the length of
the shorter argument, with padding True the shorter one is extended at the end. So
  x >> d bytes  is  zeros(d) ++ x   (longer; a truncating and/xor with an n-byte value cuts it)
  x << d bytes  is  x[d:]           (shorter; a padding or/xor extends it with zeros)
"""
import hashlib

from u import *

BIG = 1 << 30


class Bits:
    def __init__(self, p, k):
        """`k` is a keccak1.Keccak1 on the same prelude (hoisted and/or/xor, zeros, ones, rep)."""
        self.p, self.k = p, k
        self._memo = {}

    # ------------------------------------------------------------ constants

    def const(self, bs):
        """A variable holding the constant `bs`, built at start-up from its structure:
        runs become replicateByte, repetitions become doubling appends, the rest is split
        in halves; only pieces of at most 8 bytes are written into the script."""
        bs = bytes(bs)
        if bs in self._memo:
            return self._memo[bs]
        k, n = self.k, len(bs)
        name = "c" + hashlib.sha1(bs).hexdigest()[:10]
        if n <= 8:
            v = self.p.hoist(name, lambda: B(bs)) if n > 2 else B(bs)
        elif bs.count(bs[0]) == n:
            v = k.zeros(n) if bs[0] == 0 else (k.ones(n) if bs[0] == 255 else
                                               self.p.hoist(name, lambda: bi("replicateByte", n, bs[0])))
        else:
            u = _period(bs)
            if u < n:
                v = k.rep(name, self.const(bs[:u]), n // u)
            else:
                cut = _best_cut(bs)
                left, right = self.const(bs[:cut]), self.const(bs[cut:])
                v = self.p.hoist(name, lambda: bi("appendByteString", left, right))
        self._memo[bs] = v
        return v

    # ------------------------------------------------------------ shifts

    def shr(self, x, d):
        """x >> d bytes, as a string d bytes longer."""
        return bi("appendByteString", self.k.zeros(d), x)

    def shl(self, x, d):
        """x << d bytes, as a string d bytes shorter."""
        return ap(self.k.sl(d, BIG), x)

    def shift_bits(self, x, bits):
        """Same length; positive moves towards the most significant end."""
        return bi("shiftByteString", x, bits)

    # ------------------------------------------------------------ delta swap

    def delta_swap(self, x, mask, delta_bits):
        """Exchange every position selected by `mask` with the one `delta_bits` above it.
        One shared function per kind (whole bytes / bits), so a stage is a call."""
        if delta_bits % 8 == 0:
            return call(self.swap_bytes_fn(), mask, delta_bits // 8, x)
        return call(self.swap_bits_fn(), mask, delta_bits, x)

    def swap_bytes_fn(self):
        k = self.k
        def build():
            m, d, x = Var("m"), Var("d"), Var("x")
            t = ap(k.andF, m, ap(k.xorF, x, bi("appendByteString", bi("replicateByte", d, 0), x)))
            return lam(["m", "d", "x"], let(t, lambda t: ap(k.xorT, ap(k.xorF, x, t),
                                                           bih("sliceByteString", d, BIG, t)), "t"))
        return self.p.hoist("dswapB", build)

    def swap_bits_fn(self):
        k = self.k
        def build():
            m, d, x = Var("m"), Var("d"), Var("x")
            t = ap(k.andF, m, ap(k.xorF, x, bi("shiftByteString", x, bi("subtractInteger", 0, d))))
            return lam(["m", "d", "x"], let(t, lambda t: ap(k.xorF, ap(k.xorF, x, t),
                                                           bi("shiftByteString", t, d)), "t"))
        return self.p.hoist("dswapb", build)

    # ------------------------------------------------------------ doubling stages of a spread

    def or_up_fn(self):
        """d -> x -> x | x << d bytes (a string of the same length)."""
        return self.p.hoist("orUp", lambda: lam(["d", "x"], ap(
            self.k.orT, Var("x"), bih("sliceByteString", Var("d"), BIG, Var("x")))))

    def or_down_fn(self):
        """d -> x -> x | x >> d bytes (a string of the same length)."""
        return self.p.hoist("orDown", lambda: lam(["d", "x"], ap(
            self.k.orF, Var("x"), bi("appendByteString", bi("replicateByte", Var("d"), 0), Var("x")))))


def _period(bs):
    """Smallest u dividing len(bs) with bs made of copies of bs[:u] (len(bs) if none)."""
    n = len(bs)
    for u in range(1, n // 2 + 1):
        if n % u == 0 and bs[:u] * (n // u) == bs:
            return u
    return n


def _best_cut(bs):
    """Where to split a constant with no period: at the end of a leading run or periodic
    prefix when there is a long one, else in the middle."""
    n = len(bs)
    run = 1
    while run < n and bs[run] == bs[0]:
        run += 1
    if run >= 8 and run < n:
        return run
    tail = 1
    while tail < n and bs[n - 1 - tail] == bs[n - 1]:
        tail += 1
    if tail >= 8 and tail < n:
        return n - tail
    half = 1
    while half * 2 < n:
        half *= 2
    return half


# ---------------------------------------------------------------- plain models (tests, mask design)

def index_mask(nbits, a, b, anti=False):
    """Mask for exchanging index bits a < b of an nbits-long string (positions as defined
    above): the lower partner of every exchanged pair. Returns (mask bytes, delta in bits).
    Plain exchange: positions with bit a = 1, bit b = 0 swap with position + 2^b - 2^a.
    Anti exchange: positions with both bits 0 swap with position + 2^a + 2^b; the two index
    bits are exchanged AND complemented."""
    assert a < b and nbits % 8 == 0
    period = 1 << (b + 1)
    unit = 0
    for pos in range(period):
        ba, bb = (pos >> a) & 1, (pos >> b) & 1
        if (not anti and ba == 1 and bb == 0) or (anti and ba == 0 and bb == 0):
            unit |= 1 << pos
    if period >= 8:
        ub = unit.to_bytes(period // 8, "big")
        assert (nbits // 8) % len(ub) == 0
        mask = ub * (nbits // 8 // len(ub))
    else:
        v = 0
        for i in range(8 // period):
            v |= unit << (i * period)
        mask = bytes([v]) * (nbits // 8)
    delta = (1 << a) + (1 << b) if anti else (1 << b) - (1 << a)
    return mask, delta


def model_delta_swap(x, mask, delta):
    """On Python ints."""
    t = ((x >> delta) ^ x) & mask
    return x ^ t ^ (t << delta)
