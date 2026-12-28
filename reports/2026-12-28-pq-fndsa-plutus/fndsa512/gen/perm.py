"""Fixed permutations of 512 cells of two bytes as Benes networks of delta swaps.

Positions p = 0..511 are the cells of a 1,024-byte string in byte order. A stage (b, S)
exchanges the cells p and p + 2^b for every p in S (bit b of p clear). The script holds one
control bit per (stage, position): expanded at start-up, every stage gets a 1,024-byte mask
with 0xffff on the cells of S.

Expansion of a control string s (64 bytes per stage, all stages of a network together):
T = s || s<<1 || ... || s<<15 (four doublings); byte j = 64 G r + m of T has as its top bit
the bit 8m + r of s (bits counted from the top of byte 0). Keeping the top bit of every even
byte and smearing it over 16 bits gives the masks, stage g at bytes [1024 g, 1024 g + 1024).
The generator writes s in the order that makes this come out right.
"""
from uplcb import *

N = 512
LOG = 9


def apply_stages(stages, data):
    data = list(data)
    for b, S in stages:
        d = 1 << b
        for p in S:
            data[p], data[p + d] = data[p + d], data[p]
    return data


def benes(src):
    """src[d] = input position whose value must end at position d. Returns stages."""
    n = len(src)
    k = n.bit_length() - 1
    assert 1 << k == n

    def route(src, k):
        # returns list of (bit, set of local positions with that bit clear) of length 2k-1
        n = 1 << k
        if k == 1:
            return [(0, {0} if src[0] == 1 else set())]
        half = n >> 1
        dest = [0] * n
        for d, s in enumerate(src):
            dest[s] = d
        side = [None] * n          # subnetwork of each input element
        for start in range(half):
            if side[src[start]] is not None:
                continue
            # loop: output pair (d, d^half); d gets its element from subnetwork 0
            d = start
            while True:
                e = src[d]
                if side[e] is not None:
                    break
                side[e] = 0
                f = e ^ half                   # input-pair partner goes to subnetwork 1
                side[f] = 1
                d2 = dest[f] ^ half            # the output partner of f's destination
                d = d2
                # element at d must come from subnetwork 0 (its pair partner came from 1)
        first = {p for p in range(half) if side[p] == 1}
        # after the first stage, element e sits at local position (e mod half) + half*side[e]
        sub = [[0] * half, [0] * half]
        for d in range(n):
            e = src[d]
            t = side[e]
            sub[t][d % half] = e % half
        last = {d for d in range(half) if side[src[d]] == 1}
        inner0 = route(sub[0], k - 1)
        inner1 = route(sub[1], k - 1)
        inner = [(b, s0 | {p + half for p in s1}) for (b, s0), (_, s1) in zip(inner0, inner1)]
        top = k - 1
        return [(top, first)] + inner + [(top, last)]

    stages = route(list(src), k)
    assert apply_stages(stages, list(range(n))) == list(src), "routing failed"
    return stages


def drop_empty(stages):
    return [(b, S) for b, S in stages if S]


def control_string(stages):
    """The stored control bits for all stages of one network (64 bytes per stage)."""
    G = len(stages)
    L = 64 * G
    bits = [0] * (8 * L)
    for g, (b, S) in enumerate(stages):
        for p in S:
            j = 1024 * g + 2 * p              # seed byte of cell p in stage g's mask
            r, m = divmod(j, L)
            assert m % 2 == 0 and r < 16
            bits[8 * m + r] = 1
    out = bytearray(L)
    for i, v in enumerate(bits):
        if v:
            out[i // 8] |= 0x80 >> (i % 8)
    return bytes(out)


def expand_model(ctrl, G):
    """Python model of the on-chain expansion (for tests)."""
    L = len(ctrl)
    s = int.from_bytes(ctrl, "big")
    nbits = 8 * L
    parts = []
    for r in range(16):
        parts.append(((s << r) & ((1 << nbits) - 1)).to_bytes(L, "big"))
    # the on-chain doubling shifts concatenations; only odd bytes differ, which are masked
    T = b"".join(parts)
    masks = []
    for g in range(G):
        mk = bytearray(1024)
        for p in range(512):
            if T[1024 * g + 2 * p] & 0x80:
                mk[2 * p] = mk[2 * p + 1] = 0xff
        masks.append(bytes(mk))
    return masks


def uplc_masks(ctrl, G, prefix="p"):
    """Bindings computing the concatenated masks (1024 G bytes) from the control string term
    ctrl (64 G bytes). Returns (bindings, name of the result)."""
    t = ctrl
    for sh in (1, 2, 4, 8):
        t = let(prefix + "A", t, cat(prefix + "A", shl(prefix + "A", I(sh))))
    binds = [(prefix + "T", t),
             (prefix + "Y0", andt(prefix + "T", sl(I(0), I(1024 * G), "pSeed")))]
    prev = prefix + "Y0"
    for i, sh in enumerate((1, 2, 4, 8)):
        cur = f"{prefix}Y{i + 1}"
        binds.append((cur, ort(prev, shl(prev, I(-sh)))))
        prev = cur
    return binds, prev


def seed_pattern(nbytes):
    """UPLC term for 0x80 0x00 repeated, at least nbytes bytes (a power of two)."""
    x = BS("8000")
    n = 2
    while n < nbytes:
        x = let("pS", x, cat("pS", "pS"))
        n *= 2
    return x


def swap_fn():
    """pSwap mask shift x: exchange the cells p and p + 2^b (shift = 16 * 2^b bits) for the
    cells p selected by mask (mask has 0xffff on p)."""
    t = andt(xort("pX", shl("pX", "pSh")), "pM")
    return lam(["pM", "pSh", "pX"], let("pT", t, xort("pX", xort("pT", shl("pT", sub(I(0), "pSh"))))))


def network_term(stages, masks_name, x):
    """Apply the stages to the term x, reading stage g's mask from masks_name."""
    for g, (b, S) in enumerate(stages):
        mask = sl(I(1024 * g), I(1024), masks_name)
        x = ap("pSwap", mask, I(16 << b), x)
    return x
