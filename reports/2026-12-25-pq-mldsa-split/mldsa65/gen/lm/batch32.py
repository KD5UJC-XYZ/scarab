"""ML-DSA-65: batch.py's wide Keccak re-parametrised to 32 states (added 2026-12-25). Five permutations cover:
  state 0        SampleInBall: SHAKE256(c~), first block
  state 1        tr = SHAKE256(pk), blocks 1..5 (unused when tr comes from the datum, as with the A1 trim)
  states 2..31   ExpandA: SHAKE128(rho || s || r) for stream n = L r + s (n = 0..29), five blocks each

Layout (kwide.py with w = 32): a lane string is 256 bytes; bit z of state i sits at position 32z + (31 - i).
Rows are extended (7 lane strings). Group bit g = 31 - i: SampleInBall 31, tr 30, ExpandA stream n at 29 - n.

Input: pk[0:680] and c~ are spread by 32 (source bit b to position 32b) with thirteen doubling stages, each
followed by its mask (a copy kept at the wrong place can never reach a kept place, see spread_fn).
Output: the 105 rate lanes of the five permutations are padded to 128 lane strings (2^18 bits) and turned
into 32 chunks of 1,024 bytes, chunk 31 - i for state i, each holding that state's 105 lanes as little-endian
bytes, by 17 exchanges of index bits (one 18-cycle; the complements needed ride on "anti" exchanges).
Both networks are planned here and checked on a plain model of every bit before anything is emitted.
"""
from u import *
import bits as BT
import params as P

W, LW = 32, 256
ROW = 7 * LW
STATE = 33 * LW
BLOCK = 23 * LW            # one absorbed SHAKE256 block in the extended layout (17 lanes + gaps)
NSRC = 1024
CT_LANES = P.CT // 8                     # 6: lanes 0..4 in row 0, lane 5 after row 0's two gap lanes
CT_SRC = 8 * (CT_LANES + 2 * (CT_LANES // 5))   # 56 bytes of c~ in the extended layout
SRC_PAD = NSRC - 5 * 184 - CT_SRC
NSPREAD = W * NSRC
T0 = W * SRC_PAD
NBITS_OUT = 8 * 128 * LW   # 2^18
assert SRC_PAD >= 0 and NBITS_OUT == 1 << 18


def cell(lane):
    return 7 * (lane // 5) + lane % 5


def lane_const(groups):
    v = 0
    for z, g in groups.items():
        v |= g << (W * z)
    return v.to_bytes(LW, "big")


def gb_stream(n):
    return 29 - n


# ------------------------------------------------------------ plans, checked on plain models

def spread_masks():
    """(level, shift bits, mask bytes) for levels 12 .. 0: t <- (t | t << 31 * 2^k) & M_k, M_k keeping the
    positions p with p mod (32 * 2^k) < 2^k."""
    out = []
    for kk in range(12, -1, -1):
        period = 4 << kk                     # bytes
        if kk >= 3:
            unit = bytes(period - (1 << (kk - 3))) + b"\xff" * (1 << (kk - 3))
        else:
            unit = bytes(period - 1) + bytes([(1 << (1 << kk)) - 1])
        out.append((kk, 31 << kk, unit * (NSPREAD // period)))
    return out


def model_spread(x):
    t = x
    for kk, d, mask in spread_masks():
        t = (t | (t << d)) & int.from_bytes(mask, "big")
    return t


def check_spread():
    """Every single-bit input lands at 32 b and nowhere else; the stages distribute over OR, so this covers all
    inputs."""
    for bpos in range(8 * NSRC):
        y = model_spread(1 << bpos)
        assert y == 1 << (32 * bpos), bpos


def transpose_plan():
    """Exchanges (a, b, anti) of index bits of the padded output string. Index bits of a position, low to high:
    source: 0-4 = 31 - i (state), 5-7 = t (bit in byte), 8-10 = j (byte in lane, little-endian), 11-17 = 127 - c
    (lane string). Target: 0-2 = t, 3-5 = 7 - j, 6-12 = 127 - c, 13-17 = i; that is chunk 31 - i, byte 8c + j,
    bit t (big-endian numbering of the string)."""
    tgt = {}
    for k in range(18):
        if k < 3:
            tgt[k] = (5 + k, False)
        elif k < 6:
            tgt[k] = (8 + k - 3, True)
        elif k < 13:
            tgt[k] = (11 + k - 6, False)
        else:
            tgt[k] = (k - 13, True)
    cur = {k: (k, False) for k in range(18)}
    plan = []
    for k in range(18):
        src, flag = tgt[k]
        m = next(q for q in range(k, 18) if cur[q][0] == src)
        if m == k:
            assert cur[k][1] == flag, ("a complement without an exchange", k)
            continue
        anti = cur[m][1] != flag
        ck, cm = cur[k], cur[m]
        cur[k] = (cm[0], cm[1] ^ anti)
        cur[m] = (ck[0], ck[1] ^ anti)
        plan.append((min(k, m), max(k, m), anti))
    assert all(cur[k] == tgt[k] for k in range(18)), cur
    return plan


def model_transpose(cells, plan):
    """cells: 105 lane strings (bytes) -> the 32 KB result, on Python ints."""
    x = int.from_bytes(b"".join(cells) + bytes(23 * LW), "big")
    for a, bb, anti in plan:
        mask, delta = BT.index_mask(NBITS_OUT, a, bb, anti)
        x = BT.model_delta_swap(x, int.from_bytes(mask, "big"), delta)
    return x.to_bytes(NBITS_OUT // 8, "big")


def check_transpose(plan):
    import random
    rnd = random.Random(65)
    # random lanes for every state: lane strings built from per-state 64-bit lanes
    lanes = [[rnd.getrandbits(64) for _ in range(105)] for _ in range(W)]
    cells = []
    for c in range(105):
        v = 0
        for i in range(W):
            for z in range(64):
                if (lanes[i][c] >> z) & 1:
                    v |= 1 << (W * z + (W - 1 - i))
        cells.append(v.to_bytes(LW, "big"))
    out = model_transpose(cells, plan)
    for i in range(W):
        chunk = out[1024 * (31 - i): 1024 * (31 - i) + 840]
        want = b"".join(lanes[i][c].to_bytes(8, "little") for c in range(105))
        assert chunk == want, ("transpose", i)


class Batch32:
    def __init__(self, p, k, kw, bits):
        self.p, self.k, self.kw, self.b = p, k, kw, bits
        assert kw.w == W and kw.ext
        check_spread()
        self.plan = transpose_plan()
        check_transpose(self.plan)

    def cut(self, x, off, length):
        return bi("sliceByteString", off, length, x)

    def hot_cut(self, x, off, length):
        return bih("sliceByteString", off, length, x)

    # ------------------------------------------------------------ spread by 32

    def spread_fn(self):
        k, b = self.k, self.b
        def build():
            t = bi("appendByteString", k.zeros(NSPREAD - NSRC), Var("s"))
            for kk, d, mask in spread_masks():
                if d % 8 == 0:
                    t = ap(b.or_up_fn(), d // 8, t)
                else:
                    t = let(t, lambda v, d=d: ap(k.orF, v, b.shift_bits(v, d)), "sp")
                t = ap(k.andF, b.const(mask), t)
            return lam("s", t)
        return self.p.hoist("bSpread32", build)

    # ------------------------------------------------------------ initial state and injections

    def const_state(self):
        lanes = {}
        g4 = {}
        for n in range(P.NA):
            cp = gb_stream(n)
            s, r = n % P.L, n // P.L
            val = s | (r << 8) | (0x1F << 16)
            for z in range(64):
                if (val >> z) & 1:
                    g4[z] = g4.get(z, 0) | (1 << cp)
        lanes[4] = g4
        # SampleInBall: 0x1f at byte CT of its block, 0x80 at byte 135
        lane_s, bit_s = divmod(8 * P.CT, 64)
        for z in range(5):
            lanes.setdefault(lane_s, {})
            lanes[lane_s][bit_s + z] = lanes[lane_s].get(bit_s + z, 0) | (1 << 31)
        lanes.setdefault(16, {})[63] = lanes.get(16, {}).get(63, 0) | (1 << 31)
        lanes.setdefault(20, {})[63] = lanes.get(20, {}).get(63, 0) | ((1 << 30) - 1)   # ExpandA: 0x80 at byte 167
        out = bytearray(STATE)
        for lane, groups in lanes.items():
            off = LW * cell(lane)
            c = lane_const(groups)
            out[off:off + LW] = bytes(x | y for x, y in zip(out[off:off + LW], c))
        return bytes(out)

    def source(self, pk, ctilde):
        k = self.k
        x = ap(k.swap8_fn(680 + P.CT), bi("appendByteString", self.cut(pk, 0, 680), ctilde))
        def body(x):
            z16 = k.zeros(16)
            blk = self.p.hoist("bSrcBlk", lambda: lam(["x", "o"], k.cat(
                bih("sliceByteString", Var("o"), 40, Var("x")), z16,
                bih("sliceByteString", bi("addInteger", Var("o"), 40), 40, Var("x")), z16,
                bih("sliceByteString", bi("addInteger", Var("o"), 80), 40, Var("x")), z16,
                bih("sliceByteString", bi("addInteger", Var("o"), 120), 16, Var("x")))))
            ct_parts = [self.cut(x, 680, 40), z16, self.cut(x, 720, P.CT - 40)] if P.CT > 40 else [self.cut(x, 680, P.CT)]
            return k.cat(*([k.zeros(SRC_PAD)] + [ap(blk, x, 136 * i) for i in range(5)] + ct_parts))
        return let(x, body, "sw")

    def start(self, pk, ctilde, cont):
        k, b = self.k, self.b
        def with_t(t):
            def rep30(x):
                # group bit 0 -> group bits 0..29 (the 30 ExpandA streams)
                y = let(x, lambda v: ap(k.orF, v, b.shift_bits(v, 1)))
                y = let(y, lambda v: ap(k.orF, v, b.shift_bits(v, 2)))
                y = let(y, lambda v: ap(k.orF, v, b.shift_bits(v, 4)))
                y = let(y, lambda v: ap(k.orT, v, b.shl(v, 1)))
                return let(y, lambda v: ap(k.orF, v, b.shift_bits(v, 14)))
            rho30 = rep30(self.cut(t, T0, 4 * LW))
            sib = b.shift_bits(self.cut(t, T0 + 5 * BLOCK, (CT_SRC // 8) * LW), 31)
            s0 = ap(k.orT, b.const(self.const_state()),
                    ap(k.orT, self.inject(t, 0), ap(k.orT, rho30, sib)))
            return cont(s0, t)
        return let(ap(self.spread_fn(), self.source(pk, ctilde)), with_t, "T")

    def inject(self, t, blk):
        """Key block `blk` (0..4) as tr's bits (group bit 30), extended layout, 23 lane strings."""
        return self.b.shift_bits(self.cut(t, T0 + BLOCK * blk, BLOCK), 30)

    # ------------------------------------------------------------ the 32 streams

    def rate_cells(self, s):
        fn = self.p.hoist("bRate32", lambda: lam("s", self.k.cat(*(
            [self.hot_cut(Var("s"), ROW * y, 5 * LW) for y in range(4)] + [self.hot_cut(Var("s"), 4 * ROW, LW)]))))
        return [ap(fn, s)]

    def streams_fn(self):
        """105 lane cells (26,880 bytes) -> 32 chunks of 1,024 bytes: chunk 31 - i holds state i's 105 rate lanes
        as little-endian bytes (840 bytes used)."""
        k, b = self.k, self.b
        def build():
            t = bi("appendByteString", Var("x"), k.zeros(23 * LW))
            for a, bb, anti in self.plan:
                mask, delta = BT.index_mask(NBITS_OUT, a, bb, anti)
                if delta % 8 == 0 and delta // 8 > 8192:
                    # replicateByte stops at 8,192 bytes: a whole-byte move that long goes through the bit shift
                    t = call(b.swap_bits_fn(), b.const(mask), delta, t)
                else:
                    t = b.delta_swap(t, b.const(mask), delta)
            return lam("x", t)
        return self.p.hoist("bStreams32", build)

    def stream_off(self, n):
        """Where ExpandA stream n (state 2 + n) starts in the result of streams_fn."""
        return 1024 * (31 - (2 + n))

    def sib_block(self, S):
        """The first SHAKE256(c~) block (136 bytes, stream order), from the result of streams_fn (a variable)."""
        return self.cut(S, 1024 * 31, 136)
