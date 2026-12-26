"""Five permutations of an 18-state Keccak that cover:
  state 0        SampleInBall: SHAKE256(c~), first block
  state 1        tr = SHAKE256(pk), blocks 1..5 (the other five run on the single-state code)
  states 2..17   ExpandA: SHAKE128(rho || s || r) for stream n = 4r + s, five blocks each

Layout (see kwide.py): a lane string is 144 bytes; bit z of state i sits at position
18z + (17 - i). Rows are extended (7 lane strings, the last two unused between rounds).

Input side: the key bytes and c~ are bit-spread by 18 in one pass (13 doubling stages).
Output side: the 105 rate lanes of the five permutations are compacted from 18 to 16 bits
per group (dropping states 0 and 1), then twelve exchanges of index bits turn
[lane][byte][bit][stream] into [stream][lane][byte][bit], i.e. the 16 byte streams.
"""
from u import *
import bits as BT

W, LW = 18, 144
ROW = 7 * LW
STATE = 33 * LW
BLOCK = 23 * LW            # one absorbed SHAKE256 block in the extended layout (17 lanes + gaps)
SRC_PAD = 72               # zero bytes in front of the source, to make it 1,024 bytes
NSRC = 1024                # source bytes of the spread: padding, five gapped key blocks, then c~
NSPREAD = 18 * NSRC
T0 = 18 * SRC_PAD          # where the spread of the first key block starts


def cell(lane):
    """Index of the lane string of FIPS lane `lane` (= 5y + x) in the extended layout."""
    return 7 * (lane // 5) + lane % 5


def lane_const(groups):
    """144-byte constant from {z: 18-bit group value}."""
    v = 0
    for z, g in groups.items():
        v |= g << (18 * z)
    return v.to_bytes(LW, "big")


def tail(unit, n):
    """The last n bytes of `unit` repeated (a periodic mask lined up at the low end)."""
    reps = n // len(unit) + 1
    return (unit * reps)[-n:]


class Batch:
    def __init__(self, p, k, kw, bits):
        self.p, self.k, self.kw, self.b = p, k, kw, bits
        assert kw.w == W and kw.ext

    def cut(self, x, off, length):
        return bi("sliceByteString", off, length, x)

    def hot_cut(self, x, off, length):
        return bih("sliceByteString", off, length, x)

    # ------------------------------------------------------------ spread by 18

    def spread_fn(self):
        """NSRC source bytes -> NSPREAD bytes with source bit b at position 18b.
        Thirteen doubling stages x <- x | x << 17 * 2^k, k = 12 .. 0. A mask is needed only after
        every fourth stage: until then a bit has at most 16 copies, 17 * 2^k apart, and no copy
        of one bit can land where another bit is kept (that would need 18 of them)."""
        k, b = self.k, self.b
        def build():
            def mask(kk):
                if kk >= 3:
                    unit = bytes(17 << (kk - 3)) + b"\xff" * (1 << (kk - 3))
                else:
                    period = 18 << kk
                    v = sum(((1 << (1 << kk)) - 1) << (j * period) for j in range(72 // period))
                    unit = v.to_bytes(9, "big")
                return b.const(unit * (NSPREAD // len(unit)))
            t = bi("appendByteString", k.zeros(NSPREAD - NSRC), Var("s"))
            for kk in range(12, -1, -1):
                d = 17 << kk
                if kk >= 3:
                    t = ap(b.or_up_fn(), d // 8, t)
                else:
                    t = let(t, lambda v, d=d: ap(k.orF, v, b.shift_bits(v, d)), "sp")
                if kk in (9, 5, 1, 0):
                    t = ap(k.andF, mask(kk), t)
            return lam("s", t)
        return self.p.hoist("bSpread", build)

    # ------------------------------------------------------------ initial state and injections

    def const_state(self):
        """Everything in the first absorbed blocks that does not depend on the inputs."""
        lanes = {}
        g4 = {}
        for n in range(16):
            cp = 15 - n                       # group bit of ExpandA stream n (state 2 + n)
            s, r = n & 3, n >> 2
            val = s | (r << 8) | (0x1F << 16)
            for z in range(64):
                if (val >> z) & 1:
                    g4[z] = g4.get(z, 0) | (1 << cp)
        for z in range(5):                     # SampleInBall: byte 32 of its block is 0x1f
            g4[z] = g4.get(z, 0) | (1 << 17)
        lanes[4] = lane_const(g4)
        lanes[16] = lane_const({63: 1 << 17})              # SampleInBall: 0x80 at byte 135
        lanes[20] = lane_const({63: 0xFFFF})               # ExpandA: 0x80 at byte 167
        out = bytearray(STATE)
        for lane, c in lanes.items():
            off = LW * cell(lane)
            out[off:off + LW] = c
        return bytes(out)

    def source(self, pk, ctilde):
        """pk[0:680] and c~ as big-endian lanes, with two zero lanes after each row of five."""
        k = self.k
        x = ap(k.swap8_fn(712), bi("appendByteString", self.cut(pk, 0, 680), ctilde))
        def body(x):
            z16 = k.zeros(16)
            blk = self.p.hoist("bSrcBlk", lambda: lam(["x", "o"], k.cat(
                bih("sliceByteString", Var("o"), 40, Var("x")), z16,
                bih("sliceByteString", bi("addInteger", Var("o"), 40), 40, Var("x")), z16,
                bih("sliceByteString", bi("addInteger", Var("o"), 80), 40, Var("x")), z16,
                bih("sliceByteString", bi("addInteger", Var("o"), 120), 16, Var("x")))))
            return k.cat(*([k.zeros(SRC_PAD)] + [ap(blk, x, 136 * i) for i in range(5)] + [self.cut(x, 680, 32)]))
        return let(x, body, "sw")

    def start(self, pk, ctilde, cont):
        """cont(state0, spread) -> term. `spread` holds the injections of blocks 2..5."""
        k, b = self.k, self.b
        def with_t(t):
            def rep16(x):
                # group bit 0 -> group bits 0..15
                y = let(x, lambda v: ap(k.orF, v, b.shift_bits(v, 1)))
                y = let(y, lambda v: ap(k.orF, v, b.shift_bits(v, 2)))
                y = let(y, lambda v: ap(k.orF, v, b.shift_bits(v, 4)))
                return let(y, lambda v: ap(k.orT, v, b.shl(v, 1)))
            rho16 = rep16(self.cut(t, T0, 4 * LW))
            sib = b.shift_bits(self.cut(t, T0 + 5 * BLOCK, 4 * LW), 17)
            s0 = ap(k.orT, b.const(self.const_state()),
                    ap(k.orT, self.inject(t, 0), ap(k.orF, rho16, sib)))
            return cont(s0, t)
        return let(ap(self.spread_fn(), self.source(pk, ctilde)), with_t, "T")

    def inject(self, t, blk):
        """Key block `blk` (0..4) as tr's bits (group bit 16), extended layout, 23 lane strings."""
        return self.cut(t, T0 + BLOCK * blk + 2, BLOCK)

    # ------------------------------------------------------------ one state out of the batch

    def compact_fn(self):
        """A string of lane cells holding one state at group bit 16 -> the same cells with the
        64 lane bits together at positions 16..79 (bytes 134..141 of each cell)."""
        k, b = self.k, self.b
        def build():
            t = Var("x")
            for kk in range(6):
                d = 17 << kk
                if kk >= 3:
                    t = ap(b.or_down_fn(), d // 8, t)
                else:
                    t = let(t, lambda x, d=d: ap(k.orF, x, b.shift_bits(x, -d)), "cp")
                if kk in (3, 5):          # 16 copies at most in between: none can alias
                    period = 36 << kk
                    v = ((1 << (2 << kk)) - 1) << 16
                    m = b.const(tail(v.to_bytes(period // 8, "big"), STATE))
                    t = ap(k.andF, m, t)
            return lam("x", t)
        return self.p.hoist("bCompact", build)

    def take_state(self, cells, c_prime, lanes):
        """The lanes `lanes` (FIPS indices) of the state at group bit c_prime (16 or 17), as
        big-endian 8-byte lanes. `cells` is a variable holding lane cells from offset 0."""
        k, b = self.k, self.b
        g = (1 << c_prime)
        m = b.const(tail((g | (g << 18) | (g << 36) | (g << 54)).to_bytes(9, "big"), STATE))
        x = ap(k.andF, m, cells)
        if c_prime == 17:
            x = b.shift_bits(x, -1)
        row5 = self.p.hoist("bRow5", lambda: lam(["y", "o"], k.cat(*[
            bih("sliceByteString", bi("addInteger", Var("o"), LW * x + 134), 8, Var("y")) for x in range(5)])))
        lanes = list(lanes)
        def gather(y):
            parts = [ap(row5, y, ROW * r) for r in range(len(lanes) // 5)]
            parts += [self.cut(y, LW * cell(L) + 134, 8) for L in lanes[5 * (len(lanes) // 5):]]
            return k.cat(*parts)
        return let(ap(self.compact_fn(), x), gather, "st")

    # ------------------------------------------------------------ the 16 streams

    def rate_cells(self, s):
        """The 21 rate lanes of SHAKE128 from a state (a variable): 105 = 5 x 21 cells in all."""
        fn = self.p.hoist("bRate", lambda: lam("s", self.k.cat(*(
            [self.hot_cut(Var("s"), ROW * y, 5 * LW) for y in range(4)] + [self.hot_cut(Var("s"), 4 * ROW, LW)]))))
        return [ap(fn, s)]

    def streams_fn(self):
        """105 lane cells (15,120 bytes) -> 16,384 bytes: two halves of 16 chunks of 512 bytes;
        stream n is chunk 15 - (n xor 4) of the first half, then of the second (328 bytes used)."""
        k, b = self.k, self.b
        n_in = 105 * LW
        def build():
            t = Var("x")
            # 18 -> 16 bits per group, towards the low end of each cell. The first stage also
            # drops the two bits of the other states; after it everything outside the kept
            # fields is zero, so a later stage only lifts the upper field out and puts it back
            # 2 * 2^k bits lower (one mask).
            for kk in range(6):
                period = 36 << kk
                lo = (1 << (16 << kk)) - 1
                def unit(v):
                    if period >= 72:
                        return v.to_bytes(period // 8, "big")
                    return (v | (v << 36)).to_bytes(9, "big")
                d = 2 << kk
                down = (lambda x, d=d: b.shr(x, d // 8)) if d % 8 == 0 else (lambda x, d=d: b.shift_bits(x, -d))
                if kk == 0:
                    mlo, mhi = b.const(tail(unit(lo), n_in)), b.const(tail(unit(lo << 16), n_in))
                    st = lambda x, mlo=mlo, mhi=mhi, down=down: ap(k.orF, ap(k.andF, mlo, x), ap(k.andF, mhi, down(x)))
                else:
                    mup = b.const(tail(unit(lo << (18 << kk)), n_in))
                    st = lambda x, mup=mup, down=down: let(ap(k.andF, mup, x), lambda u: ap(
                        k.xorF, ap(k.xorF, x, u), down(u)), "u")
                t = let(t, st, "c16")
            # the three exchanges that move single bits inside a byte commute with the rest and
            # act inside 16-byte groups: done here, before the string grows to 128 lanes
            early = [sw for sw in STREAM_SWAPS if sw[0] < 3]
            for a, bb, anti in early:
                mask, delta = BT.index_mask(8 * n_in, a, bb, anti)
                t = b.delta_swap(t, b.const(mask), delta)
            # drop the 16 empty bytes on top of every cell (one shared function per 21 cells,
            # i.e. per permutation); pad to 128 lanes
            strip = self.p.hoist("bStrip7", lambda: lam(["y", "o"], k.cat(*[
                bih("sliceByteString", bi("addInteger", Var("o"), LW * i + 16), 128, Var("y")) for i in range(7)])))
            t = let(t, lambda x: bi("appendByteString",
                                    k.cat(*[ap(strip, x, 7 * LW * blk) for blk in range(15)]),
                                    k.zeros(23 * 128)), "g")
            nbits = 8 * 128 * 128
            for a, bb, anti in STREAM_SWAPS:
                if (a, bb, anti) in early:
                    continue
                mask, delta = BT.index_mask(nbits, a, bb, anti)
                m = b.const(mask)
                t = b.delta_swap(t, m, delta)
            return lam("x", t)
        return self.p.hoist("bStreams", build)

    def stream(self, s, n):
        """Stream n (840 bytes) out of the result of streams_fn (a variable)."""
        off = 512 * (15 - (n ^ 4))
        return bi("appendByteString", self.cut(s, off, 512), self.cut(s, 8192 + off, 328))


# Exchanges of index bits, in order. Index bits of the 128-lane string, low to high:
# 0-3 stream (as 15 - n), 4-6 bit in byte, 7-9 byte in lane, 10-15 lane (as 63 - lane mod 64),
# 16 half. Wanted: 0-2 bit, 3-5 byte (complemented: big-endian lane -> stream order),
# 6-11 lane, 12-15 stream. An "anti" exchange also complements both bits; it is used where a
# byte-index bit meets a stream bit, which only renames the streams.
STREAM_SWAPS = [
    (0, 4, False), (4, 8, True), (8, 12, False),
    (1, 5, False), (5, 9, True), (9, 13, False),
    (2, 6, False), (6, 10, False), (10, 14, False),
    (3, 7, True), (7, 11, False), (11, 15, False),
]
