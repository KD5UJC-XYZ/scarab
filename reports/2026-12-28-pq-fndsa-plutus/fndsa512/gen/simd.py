"""SIMD helpers on byte strings: periodic masks, field dilation and contraction.

Bit positions count from the top of byte 0 (shiftByteString order). A string of n cells of
b bits holds cell i at bits [i b, (i+1) b).
"""
from uplcb import *

_fresh = [0]


def fresh(prefix):
    _fresh[0] += 1
    return f"{prefix}{_fresh[0]}"


def bits_to_bytes(bits):
    assert len(bits) % 8 == 0
    out = bytearray(len(bits) // 8)
    for i, v in enumerate(bits):
        if v:
            out[i // 8] |= 0x80 >> (i % 8)
    return bytes(out)


def runs_term(bits):
    """A term building the byte string for a bit pattern made of byte-aligned runs, or a
    constant when it is short."""
    data = bits_to_bytes(bits)
    if len(data) <= 40:
        return BS(data)
    # split into runs of equal bytes
    terms = []
    i = 0
    while i < len(data):
        j = i
        while j < len(data) and data[j] == data[i]:
            j += 1
        if j - i >= 4:
            terms.append(rep(I(j - i), I(data[i])))
        else:
            terms.append(BS(data[i:j]))
        i = j
    t = terms[-1]
    for x in reversed(terms[:-1]):
        t = cat(x, t)
    return t


def periodic_term(period_bits, copies):
    """A term for the pattern repeated `copies` times (a power of two)."""
    t = runs_term(period_bits)
    c = 1
    while c < copies:
        v = fresh("sP")
        t = let(v, t, cat(v, v))
        c *= 2
    assert c == copies
    return t


def dilate_masks(n, a, b):
    """[(B, mask term)] for the top-down dilation of n a-bit fields into b-bit cells."""
    out = []
    B = n // 2
    while B >= 1:
        period = 2 * B * b
        bits = [0] * period
        for k in range(B * a, 2 * B * a):
            bits[k] = 1
        out.append((B, periodic_term(bits, n // (2 * B))))
        B //= 2
    return out


def dilate(x, n, a, b, masks, prefix):
    """Bindings: x (a term, n*b bits long, fields packed at the start) -> cells right-aligned.
    masks: names of the masks from dilate_masks, in the same order. Returns (binds, name)."""
    binds = []
    cur = x
    B = n // 2
    for mname in masks:
        m = f"{prefix}m{B}"
        y = f"{prefix}x{B}"
        binds.append((m, andt(cur, mname)))
        binds.append((y, ort(xort(cur, m), shl(m, I(-B * (b - a))))))
        cur = y
        B //= 2
    if b > a:
        last = f"{prefix}r"
        binds.append((last, shl(cur, I(-(b - a)))))
        cur = last
    return binds, cur


def contract(x, n, a, b, masks, prefix):
    """Inverse of dilate: n right-aligned a-bit values in b-bit cells -> packed at the start.
    masks are the dilation masks (same order, top-down); each is shifted to select the
    upper half of a block in the dilated layout."""
    binds = []
    cur = f"{prefix}l"
    binds.append((cur, shl(x, I(b - a))))
    Bs = []
    B = n // 2
    while B >= 1:
        Bs.append(B)
        B //= 2
    for B, mname in reversed(list(zip(Bs, masks))):
        m = f"{prefix}m{B}"
        y = f"{prefix}x{B}"
        binds.append((m, andt(cur, shl(mname, I(-B * (b - a))))))
        binds.append((y, ort(xort(cur, m), shl(m, I(B * (b - a))))))
        cur = y
    return binds, cur


# ---------------------------------------------------------------- Python models

def model_pack(vals, w):
    x = 0
    for v in vals:
        x = (x << w) | v
    return x


def model_cells(data, n, b):
    x = int.from_bytes(data, "big")
    tot = 8 * len(data)
    return [(x >> (tot - (i + 1) * b)) & ((1 << b) - 1) for i in range(n)]


def zeros(n):
    """n zero bytes (replicateByte takes at most 8192)."""
    if n <= 8192:
        return rep(I(n), I(0))
    return cat(rep(I(8192), I(0)), zeros(n - 8192))


def bigrep(n, v):
    if n <= 8192:
        return rep(I(n), I(v))
    return cat(rep(I(8192), I(v)), bigrep(n - 8192, v))


def _repeat_to(p, name, pattern_term, P, L):
    """Bind name to the P-byte pattern repeated to exactly L bytes."""
    t, size = pattern_term, P
    n = 0
    while size < L:
        v = f"{name}d{n}"
        n += 1
        t = let(v, t, cat(v, v))
        size *= 2
    if size > L:
        t = sl(I(0), I(L), t)
    return p.bind(name, t)


def _period_pattern(P, lo, hi):
    """Term for a P-byte string with bits [lo, hi) set (bits from the top of byte 0)."""
    if lo % 8 == 0 and hi % 8 == 0:
        parts = [(lo // 8, 0), ((hi - lo) // 8, 255), (P - hi // 8, 0)]
        terms = [bigrep(n, v) if n > 4 else BS(bytes([v]) * n) for n, v in parts if n > 0]
        t = terms[-1]
        for x in reversed(terms[:-1]):
            t = cat(x, t)
        return t
    bits = [0] * (8 * P)
    for i in range(lo, hi):
        bits[i] = 1
    data = bits_to_bytes(bits)
    head = data.rstrip(b"\x00")
    if P - len(head) > 4:
        return cat(BS(head), zeros(P - len(head)))
    return BS(data)


def dilate_general(p, x, n, a, b, pre):
    """Dilate n a-bit fields (packed at the start of x, which is already n*b/8 bytes long)
    into b-bit cells, value right-aligned. Works for any n; masks are built here."""
    L = n * b // 8
    K = (n - 1).bit_length()
    cur = x
    for k in reversed(range(K)):
        P = (1 << (k + 1)) * b // 8 if ((1 << (k + 1)) * b) % 8 == 0 else None
        assert P is not None
        lo, hi = (1 << k) * a, (1 << (k + 1)) * a
        if P >= L:
            mask = p.bind(f"{pre}M{k}", sl(I(0), I(L), _period_pattern(P, lo, hi)) if P > L else _period_pattern(P, lo, hi))
        else:
            mask = _repeat_to(p, f"{pre}M{k}", _period_pattern(P, lo, hi), P, L)
        m = p.bind(f"{pre}m{k}", andt(cur, mask))
        cur = p.bind(f"{pre}x{k}", ort(xort(cur, m), shl(m, I(-(1 << k) * (b - a)))))
    if b > a:
        cur = p.bind(f"{pre}r", shl(cur, I(-(b - a))))
    return cur
