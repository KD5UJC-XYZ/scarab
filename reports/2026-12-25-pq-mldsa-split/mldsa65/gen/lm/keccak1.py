"""Keccak-f[1600] on one 200-byte state, and the SHAKE256 sponge built on it.

State layout: 25 lanes in FIPS 202 order (index 5y + x), each lane stored BIG-endian, so a
lane rotation left by r is `rotateByteString lane r`. FIPS bytes are little-endian per lane,
so data is byte-swapped within 8-byte groups (`swap8`) on the way in and out.

One round costs about 380 evaluated nodes; the step count, not the byte work, is the price
(81% of a permutation's fee), so the round is written to keep nodes down:
  theta  column parity = xor of the five 40-byte rows; D from three rotations of that string;
  rho+pi each lane is sliced, rotated and appended straight into its new place;
  chi    whole-state, the x+1 and x+2 neighbours taken as two masked byte shifts;
  iota   one xor of the 8-byte constant into the front of the state.
"""
from u import *

RC = [
    0x0000000000000001, 0x0000000000008082, 0x800000000000808A, 0x8000000080008000,
    0x000000000000808B, 0x0000000080000001, 0x8000000080008081, 0x8000000000008009,
    0x000000000000008A, 0x0000000000000088, 0x0000000080008009, 0x000000008000000A,
    0x000000008000808B, 0x800000000000008B, 0x8000000000008089, 0x8000000000008003,
    0x8000000000008002, 0x8000000000000080, 0x000000000000800A, 0x800000008000000A,
    0x8000000080008081, 0x8000000000008080, 0x0000000080000001, 0x8000000080008008,
]


def rho_offsets():
    """r[x][y] from the definition in FIPS 202, section 3.2.2."""
    r = [[0] * 5 for _ in range(5)]
    x, y = 1, 0
    for t in range(24):
        r[x][y] = ((t + 1) * (t + 2) // 2) % 64
        x, y = y, (2 * x + 3 * y) % 5
    return r


RHO = rho_offsets()


def pi_sources():
    """For each destination lane index 5Y + X: (source lane index, rotation)."""
    out = [None] * 25
    for x in range(5):
        for y in range(5):
            X, Y = y, (2 * x + 3 * y) % 5
            out[5 * Y + X] = (5 * y + x, RHO[x][y])
    return out


PI = pi_sources()

# ---------------------------------------------------------------- plain model (for tests)

M64 = (1 << 64) - 1


def model_f(lanes):
    a = list(lanes)
    for rc in RC:
        c = [a[x] ^ a[x + 5] ^ a[x + 10] ^ a[x + 15] ^ a[x + 20] for x in range(5)]
        d = [c[(x - 1) % 5] ^ (((c[(x + 1) % 5] << 1) | (c[(x + 1) % 5] >> 63)) & M64) for x in range(5)]
        a = [a[i] ^ d[i % 5] for i in range(25)]
        b = [0] * 25
        for dst, (src, r) in enumerate(PI):
            b[dst] = ((a[src] << r) | (a[src] >> (64 - r))) & M64 if r else a[src]
        a = [b[i] ^ (~b[5 * (i // 5) + (i + 1) % 5] & M64 & b[5 * (i // 5) + (i + 2) % 5]) for i in range(25)]
        a[0] ^= rc
    return a


def model_shake(rate, msg, outlen):
    lanes = [0] * 25
    pad = bytearray(msg) + b"\x1f"
    pad += b"\x00" * (-len(pad) % rate)
    pad[-1] |= 0x80
    for off in range(0, len(pad), rate):
        for i in range(rate // 8):
            lanes[i] ^= int.from_bytes(pad[off + 8 * i:off + 8 * i + 8], "little")
        lanes = model_f(lanes)
    out = b""
    while len(out) < outlen:
        out += b"".join(l.to_bytes(8, "little") for l in lanes[:rate // 8])
        if len(out) < outlen:
            lanes = model_f(lanes)
    return out[:outlen]


# ---------------------------------------------------------------- generator

class Keccak1:
    """Adds the single-state permutation and helpers to a prelude `p` (u.Pre)."""

    def __init__(self, p):
        self.p = p
        h = p.hoist
        self.andF = h("andF", lambda: bi("andByteString", FALSE))
        self.orF = h("orF", lambda: bi("orByteString", FALSE))
        self.orT = h("orT", lambda: bi("orByteString", TRUE))
        self.xorF = h("xorF", lambda: bi("xorByteString", FALSE))
        self.xorT = h("xorT", lambda: bi("xorByteString", TRUE))

    # -- small pieces -------------------------------------------------------

    def sl(self, off, length):
        """A slice with fixed bounds, bound once: `[sl x]` is 2 nodes plus x."""
        return self.p.hoist(f"sl{off}_{length}", lambda: bi("sliceByteString", off, length))

    DOUBLINGS = (8, 4, 3, 2, 1)
    doubling_log = []

    def doubles(self, t, n):
        """t appended to itself n times over (2^n copies). The helpers double 8, 4, 3, 2 or 1
        times in one call: the same steps as n separate calls, a fraction of the script."""
        self.doubling_log.append(n)
        for size in self.DOUBLINGS:
            while n >= size:
                t = ap(self._doubler(size), t)
                n -= size
        return t

    def _doubler(self, size):
        def build():
            def go(v, left):
                d = bi("appendByteString", v, v)
                return d if left == 1 else let(d, lambda w: go(w, left - 1), "d")
            return lam("v", go(Var("v"), size))
        return self.p.hoist("dbl" if size == 1 else f"dbl{size}", build)

    def rep(self, name, unit, times):
        """A constant made of `times` copies of `unit`, built at start-up by doubling (keeps the
        script small): the binary digits of `times` from the top, a doubling per digit and one
        more copy of the unit where the digit is 1."""
        def build():
            t, pending = term(unit), 0
            for digit in bin(times)[3:]:
                pending += 1
                if digit == "1":
                    t = bi("appendByteString", self.doubles(t, pending), unit)
                    pending = 0
            return self.doubles(t, pending)
        return self.p.hoist(name, build)

    def zeros(self, n):
        return self.fill(n, 0)

    def ones(self, n):
        return self.fill(n, 255)

    def fill(self, n, byte):
        """n copies of one byte. replicateByte takes at most 8192, longer runs are appended."""
        tag = "z" if byte == 0 else ("o" if byte == 255 else f"f{byte}_")
        if n <= 8192:
            if byte in (0, 255):        # the two common runs: a helper saves 2.6 bytes per run
                run = self.p.hoist("runZ" if byte == 0 else "runO",
                                   lambda: lam("n", bi("replicateByte", Var("n"), byte)))
                return self.p.hoist(f"{tag}{n}", lambda: ap(run, n))
            return self.p.hoist(f"{tag}{n}", lambda: bi("replicateByte", n, byte))
        q, r = divmod(n, 8192)
        def build():
            t = self.rep(f"{tag}{8192}x{q}", self.fill(8192, byte), q) if q > 1 else self.fill(8192, byte)
            return bi("appendByteString", t, self.fill(r, byte)) if r else t
        return self.p.hoist(f"{tag}{n}", build)

    def cat(self, *parts):
        """Balanced tree of appends."""
        parts = [term(x) for x in parts]
        while len(parts) > 1:
            nxt = [bi("appendByteString", parts[i], parts[i + 1]) for i in range(0, len(parts) - 1, 2)]
            if len(parts) % 2:
                nxt.append(parts[-1])
            parts = nxt
        return parts[0]

    # -- the round ----------------------------------------------------------

    def round_fn(self):
        """rc -> state -> state.

        theta: with S || S at hand, the xor of S and its four cyclic row shifts (slices) has the
        column parity C in EVERY row, so D needs no spreading. D[x] = C[x-1] xor rotl(C[x+1], 1):
        the first is C moved one lane down (its last lane, then C), the second is C turned 65
        bits, whose lowest bit of every lane belongs one lane further on. One rotation in all.
        (The whole-state moves and the masks bound together with their `and` follow the landed
        entry maxalexweber1-try7.)"""
        def build():
            andF, orF, orT, xorF, xorT = self.andF, self.orF, self.orT, self.xorF, self.xorT
            h = self.p.hoist
            z8, f8 = self.zeros(8), self.ones(8)
            a_not_lsb = h("kaNotLsb", lambda: ap(andF, self.rep("kNotLsb", B("fffffffffffffffe"), 25)))
            a_lsb = h("kaLsb", lambda: ap(andF, self.rep("kLsb", B("0000000000000001"), 25)))
            z32, z24 = self.zeros(32), self.zeros(24)
            a_f4 = h("kaF4", lambda: ap(andF, self.rep("kF4", h("kF4u", lambda: bi("appendByteString", self.ones(32), z8)), 5)))
            a_l1 = h("kaL1", lambda: ap(andF, self.rep("kL1", h("kL1u", lambda: bi("appendByteString", z32, f8)), 5)))
            a_f3 = h("kaF3", lambda: ap(andF, self.rep("kF3", h("kF3u", lambda: bi("appendByteString", self.ones(24), self.zeros(16))), 5)))
            a_l2 = h("kaL2", lambda: ap(andF, self.rep("kL2", h("kL2u", lambda: bi("appendByteString", z24, self.ones(16))), 5)))
            rot = lambda x, k: bi("rotateByteString", x, k)
            app = lambda a, b: bi("appendByteString", a, b)

            def body(rc, s):
                def with_ss(ss):
                    # the five cyclic row shifts of the state xored: the column parity in every row
                    c = s
                    for r in range(1, 5):
                        c = ap(xorF, c, ap(self.sl(40 * r, 200), ss))
                    return let(c, with_c, "c")

                def with_c(c):
                    # R: C turned 65 bits has rotl(C[x+1], 1) in lane x except for its lowest
                    # bit, which sits one lane further on (in the lane before it in the string).
                    # So that bit is added to C first and moves down one lane together with it.
                    def with_r(r):
                        y = ap(xorF, c, ap(a_lsb, r))
                        return let(y, lambda y: let(
                            ap(xorF, s, ap(xorF, ap(a_not_lsb, r), app(ap(self.sl(192, 8), y), y))), with_x0, "x"), "y")
                    return let(rot(c, 65), with_r, "r")

                def with_x0(x0):
                    lanes = []
                    for src, r in PI:
                        lane = ap(self.sl(8 * src, 8), x0)
                        if r:
                            lane = rot(lane, r if r <= 32 else r - 64)
                        lanes.append(lane)
                    rows = [self.cat(*lanes[5 * y:5 * y + 5]) for y in range(5)]
                    return let(self.cat(*rows), with_b, "b")

                def with_b(b):
                    chi1 = ap(orT, ap(a_f4, ap(self.sl(8, 192), b)), ap(a_l1, app(z32, b)))
                    chi2 = ap(orT, ap(a_f3, ap(self.sl(16, 184), b)), ap(a_l2, app(z24, b)))
                    return ap(xorT, rc, ap(xorF, b, ap(andF, bi("complementByteString", chi1), chi2)))

                return let(app(s, s), with_ss, "ss")

            return lam(["rc", "s"], body(Var("rc"), Var("s")))
        return self.p.hoist("kRound", build)

    def permute_fn(self):
        """state -> state. Each of the 24 rounds is bound once with its constant already
        applied, so a round costs one application here (2 steps of call overhead, not 4)."""
        def build():
            rnd = self.round_fn()
            t = Var("s")
            for i, rc in enumerate(RC):
                t = ap(self.p.hoist(f"kRnd{i}", lambda rc=rc: ap(rnd, B(rc.to_bytes(8, "big")))), t)
            return lam("s", t)
        return self.p.hoist("kPerm", build)

    def permute(self, state):
        return ap(self.permute_fn(), state)

    # -- byte order ----------------------------------------------------------

    SWAP_MAX = 2048

    def swap_fn(self):
        """Reverse the bytes of every 8-byte group of a string of at most 2,041 bytes (a
        multiple of 8): three masked exchanges (4-byte halves, 2-byte, 1-byte). The result is
        7 bytes LONGER than the input: each stage appends k bytes that only ever hold
        leftovers, never data (they sit in the half each mask drops). One set of masks serves
        every length, because the bitwise builtins cut to the shorter argument."""
        def build():
            n = self.SWAP_MAX
            stages = []
            for kk, unit in ((4, "ffffffff00000000"), (2, "ffff0000"), (1, "ff00")):
                hi = self.rep(f"kSwHi{kk}", B(unit), n // (len(unit) // 2))
                lo = self.p.hoist(f"kSwLo{kk}", lambda hi=hi: bi("complementByteString", hi))
                stages.append((kk, hi, lo))
            x = Var("x")
            t = x
            for kk, hi, lo in stages:
                def stage(v, kk=kk, hi=hi, lo=lo):
                    up = ap(self.andF, hi, ap(self.sl(kk, 1 << 20), v))               # v[k:]
                    down = ap(self.andF, lo, bi("appendByteString", self.zeros(kk), v))  # 0^k ++ v
                    return ap(self.orT, up, down)
                t = let(t, stage, "w") if t is not x else stage(x)
            return lam("x", t)
        return self.p.hoist("kSwap", build)

    def swap8_fn(self, nbytes):
        """As swap_fn, cut to exactly `nbytes` bytes."""
        assert nbytes % 8 == 0 and nbytes + 7 <= self.SWAP_MAX
        return self.p.hoist(f"kSwap{nbytes}", lambda: lam("x", ap(self.sl(0, nbytes), ap(self.swap_fn(), Var("x")))))

    def swap8_any_fn(self, max_bytes=None):
        return self.swap_fn()

    # -- SHAKE256 (rate 136) -------------------------------------------------

    RATE = 136

    def pad_fn(self):
        """msg -> msg || 1f 00.. 80, a multiple of 136 bytes (FIPS 202 pad10*1 after the SHAKE suffix)."""
        def build():
            m = Var("m")
            r = bi("modInteger", bi("lengthOfByteString", m), 136)
            body = let(r, lambda r: if_(
                bi("equalsInteger", r, 135),
                bi("appendByteString", m, B("9f")),
                bi("appendByteString", m, bi("appendByteString",
                   bi("consByteString", 0x1F, bi("replicateByte", bi("subtractInteger", 134, r), 0)), B("80")))), "r")
            return lam("m", body)
        return self.p.hoist("kPad", build)

    def absorb_fn(self):
        """state -> lane-order blocks -> state after absorbing every whole 136-byte block.
        Fewer than 136 trailing bytes are ignored (the any-length swap leaves up to 7)."""
        def build():
            first = self.sl(0, 136)
            rest = self.sl(136, 1 << 20)
            perm = self.permute_fn()
            go, s, m = Var("go"), Var("s"), Var("m")
            body = if_(bi("lessThanInteger", bi("lengthOfByteString", m), 136),
                       s,
                       call(go, go, ap(perm, ap(self.xorT, ap(first, m), s)), ap(rest, m)))
            return let(lam(["go", "s", "m"], body), lambda g: ap(g, g), "ab")
        return self.p.hoist("kAbsorb", build)

    CHUNK = 14 * 136

    def absorb_long_fn(self):
        """state -> padded message in stream order (a multiple of 136 bytes, any length) ->
        state. The byte swap works on at most 2,041 bytes, so longer input is taken 14 blocks
        at a time; a message up to 1,768 bytes (with tr in front) is one pass."""
        def build():
            go, s, m = Var("go"), Var("s"), Var("m")
            one = lambda st, part: ap(self.absorb_fn(), st, ap(self.swap_fn(), part))
            body = if_(bi("lessThanInteger", self.CHUNK, bi("lengthOfByteString", m)),
                       ap(go, go, one(s, bi("sliceByteString", 0, self.CHUNK, m)), ap(self.sl(self.CHUNK, 1 << 20), m)),
                       one(s, m))
            return let(lam(["go", "s", "m"], body), lambda g: ap(g, g), "al")
        return self.p.hoist("kAbsorbLong", build)

    def shake256_var(self, msg, outlen, swap_in=None):
        """SHAKE256 of a message of run-time length; `outlen` is 32 or 64."""
        assert outlen in (32, 64)
        state = ap(self.absorb_long_fn(), self.zeros(200), ap(self.pad_fn(), msg))
        return ap(self.swap8_fn(outlen), ap(self.sl(0, outlen), state))
