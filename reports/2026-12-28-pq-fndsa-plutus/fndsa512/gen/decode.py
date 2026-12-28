"""comp_decode of go-fn-dsa v0.3.0 (fndsa/codec.go:204-263) on chain, for the 625-byte
compressed s2 of an FN-DSA-512 signature.

The stream bit k is bit k of C = the bytes read as a little-endian integer (codec.go reads
each byte from its least significant bit). A value is a sign bit, the 7 low bits of the
magnitude (least significant first), then the high part in unary: z zeros ended by a 1.
It is accepted when z <= 6 and the magnitude m = low7 + 128 z is at most 840, it is not
"minus zero", and every bit after the 512th value is zero.

1. Spread: the 5,120 bits (5,000 and zero padding) into 16-bit cells, cell k = bit k.
2. Table, one 16-bit cell per bit position p: A(p) = 2 (9 + z(p)) and V(p), the eight bits
   from p as a little-endian byte (V = sign + 2 low7); z(p) = the zeros from p + 8, capped
   at 7 (7 or more: the value is out of range anyway). V is one multiplication of the
   spread cells; z is a sum of seven AND-ed shifted copies.
3. Walk: u = 2 p, starting at 0; 512 times: emit the two table bytes at u, u += table[u].
4. Checks on the 512 emitted cells (m <= 840, no minus zero) and on the bits after the last
   value (all zero), then the values as 16-bit cells v = 6144 + s2[i] in slot layout.
"""
import simd
from prog import Cells
from uplcb import *

NB = 5120          # stream bits handled (5,000 and zero padding)
L = 2 * NB         # bytes of a 16-bit cell table over all positions
UNROLL = 16


def walk_term(T, u0, o0, steps=512, unroll=UNROLL):
    """Term giving (constr 0 u o) after `steps` symbols; T: table name. The walk goes down
    the table: position p is the cell at byte offset 2 (NB - 1 - p), u -= table[u]."""
    assert steps % unroll == 0
    us = ["wu0"] + [f"wu{i}" for i in range(1, unroll + 1)]
    out = "wo"
    for i in range(unroll):
        out = cat(sl(us[i], I(2), T), out)
    body = ap("ws", "ws", us[unroll], out, sub("wn", I(1)))
    for i in reversed(range(unroll)):
        body = let(us[i + 1], sub(us[i], idx(T, us[i])), body)
    loop = lam(["ws", "wu0", "wo", "wn"], iff(eqi("wn", I(0)), constr(0, "wu0", "wo"), body))
    return let("wLoop", loop, ap("wLoop", "wLoop", u0, o0, I(steps // unroll)))


def build(p, payload, c16, pre="d"):
    """Bindings on p; payload: term of the 625 compressed bytes; c16: Cells(512, 2) helper.
    Fails the script on an invalid encoding. Returns the name of the 1,024-byte string of
    v = 6144 + s2[i] (slot layout: element i at byte offset 2 (511 - i)) and the name of
    the emitted cells (for tests). Table construction is bitwise only (no conversion of the
    10 KB strings to integers, which is quadratic in CPU)."""
    C = p.bind(pre + "C", le2i(payload))
    # xs: bit f (from the top) is stream bit NB - 1 - f
    xs = p.bind(pre + "xs", i2b(I(NB // 8), C))
    sb = simd.dilate_general(p, cat(xs, simd.zeros(L - NB // 8)), NB, 1, 16, pre + "s")
    # position p sits in the cell at byte offset 2 (NB - 1 - p); "cell p takes cell p + t" is
    # a shift right by 16 t bits
    ones = p.bind(pre + "one", shl(sl(I(0), I(L), "pSeed"), I(-15)))
    v = sb
    for j in range(1, 8):
        v = ort(v, shl(sb, I(-15 * j)))
    v = p.bind(pre + "v", v)
    ns = p.bind(pre + "ns", xort(sb, ones))
    z = p.bind(pre + "z1", shl(ns, I(-16 * 8)))
    zs = [z]
    for k in range(2, 8):
        z = p.bind(f"{pre}z{k}", andt(z, shl(ns, I(-16 * (8 + k - 1)))))
        zs.append(z)
    # z = number of the Z_k set (a thermometer); its binary digits, then D = 9 + z
    b0 = zs[0]
    for zk in zs[1:]:
        b0 = xort(b0, zk)
    b0 = p.bind(pre + "b0", b0)
    b1 = p.bind(pre + "b1", xort(xort(zs[1], zs[3]), zs[5]))
    b2 = zs[3]
    c2 = p.bind(pre + "c2", andt(b1, b0))
    d0 = xort(b0, ones)
    d1 = xort(b1, b0)
    d2 = xort(b2, c2)
    r3 = p.bind(pre + "r3", andt(b2, c2))
    d3 = xort(r3, ones)
    d4 = r3
    a = shl(d0, I(9))
    for i, d in enumerate((d1, d2, d3, d4), start=1):
        a = ort(a, shl(d, I(9 + i)))
    T = p.bind(pre + "T", ort(v, a))
    res = p.bind(pre + "w", walk_term(T, I(L - 2), BS(b"")))
    uend = p.bind(pre + "ue", case(res, lam(["wa", "wb"], "wa")))
    o = p.bind(pre + "o", case(res, lam(["wa", "wb"], "wb")))
    # bits from the end of the last value on are zero
    p.check(eqi(popc(shl(xs, sub(div(uend, I(2)), I(NB - 1)))), I(0)))
    # cells: byte 2i = A, byte 2i+1 = V (big-endian cell value 256 A + V)
    low7 = p.bind(pre + "l7", andt(shl(o, I(-1)), c16.lo_mask(7)))
    hiA = p.bind(pre + "hA", andt(o, i2b(I(1024), mul(c16.onesI, I(0xFF00)))))
    mint = p.bind(pre + "mi", sub(add(b2i(low7), div(b2i(hiA), I(4))), c16.const(1152)))
    top = p.bind(pre + "top", sl(I(0), I(1024), "pSeed"))
    p.check(eqi(popc(andt(i2b(I(1024), add(mint, c16.const((1 << 15) - 841))), top)), I(0)))
    sbit = p.bind(pre + "sg", andt(o, c16.ones))
    nz = i2b(I(1024), add(mint, c16.const((1 << 15) - 1)))
    p.check(eqi(popc(andt(andt(shl(sbit, I(15)), comp(nz)), top)), I(0)))
    vp = p.bind(pre + "vp", i2b(I(1024), add(mint, c16.const(6144))))
    vn = p.bind(pre + "vn", i2b(I(1024), sub(c16.const(6144), mint)))
    smask = i2b(I(1024), mul(b2i(sbit), I(0xFFFF)))
    v = p.bind(pre + "s2", xort(vp, andt(xort(vp, vn), smask)))
    return v, o
