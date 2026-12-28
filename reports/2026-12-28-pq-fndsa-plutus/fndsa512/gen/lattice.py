"""s1 = c - s2 h mod (x^512 + 1, q), the infinity-norm check on s1 and the squared-norm check,
as in go-fn-dsa v0.3.0 verify_inner (fndsa/vrfy.go:47-121) and mq.go:241-292.

s2 h: one product of the packed (base 2^40) h and s2 modulo 2^(40*512) + 1, a negacyclic
convolution. The packed z = c + KZ - s2 h has every digit in [0, 2^36), KZ = 6144 mod q, so
reducing the digits mod q gives y = s1 + 6144 directly, s1 centred in [-6144, 6144].

Norm: s1 and s2 each as a packed vector V of 512 values, times V reversed: the coefficient
of B^511 is the sum of squares (every coefficient is below 2^30 in magnitude once |s1|,
|s2| <= 840, and the base is 2^40); the two sums must be at most 34034726.

s2 = 0 is refused: go-fn-dsa accepts only if norm1 < -norm2 in uint32 (vrfy.go:120), and
-0 = 0, so an all-zero s2 never verifies there.
"""
import simd
from prog import reduce_q, Q
from uplcb import *

B = 1 << 40
W = 5
BINF = 840
BOUND = 34034726
KZ = (1 << 35) - ((1 << 35) % Q) + 6144


def build(p, cl, m1640, hI, s2v, ci, pre="L", zero_check=True):
    """Bindings and checks on p. cl: Cells(512, 5); m1640: 16->40 dilation masks; hI: h as
    an integer (cells in [0, 2q]); s2v: 16-bit cells 6144 + s2; ci: c as an integer.
    zero_check=False leaves out the s2 != 0 check: a test build only (verify.py probe-nozero)."""
    binds, s2x = simd.dilate(cat(s2v, rep(I(1536), I(0))), 512, 16, 40, m1640, pre + "s")
    for nm, t in binds:
        p.bind(nm, t)
    s2i = p.bind(pre + "s2i", b2i(s2x))
    S2 = p.bind(pre + "S2", sub(s2i, cl.const(6144)))
    # B^512 from the ones (sum of B^c, c < 512): (B - 1) * ones + 1
    bn = p.bind(pre + "Bn", add(mul(cl.onesI, I(B - 1)), I(1)))
    z = p.bind(pre + "z", mod(sub(add(ci, cl.const(KZ)), mul(hI, S2)), add(bn, I(1))))
    zb = p.bind(pre + "zb", i2b(I(W * 512), z))
    yi, yb = reduce_q(cl, pre + "R", z, zb, 1 << 36, 36, full=True)
    bit20 = p.bind(pre + "b20", i2b(I(W * 512), cl.const(1 << 20)))
    t1 = i2b(I(W * 512), add(yi, cl.const((1 << 20) - (6144 - BINF))))
    t2 = i2b(I(W * 512), add(yi, cl.const((1 << 20) - (6144 + BINF + 1))))
    p.check(eqb(andt(t1, bit20), bit20))
    p.check(eqi(popc(andt(t2, bit20)), I(0)))
    # s2 != 0 (go-fn-dsa: norm1 < -norm2 in uint32 is false when norm2 = 0)
    if zero_check:
        p.check(iff(eqi(s2i, cl.const(6144)), FALSE, TRUE))
    # squared norms: for each 512-value vector, V times V reversed; the coefficient of
    # B^511 is the sum of squares (all coefficients are below 2^30 in magnitude)
    lo8 = cl.lo_mask(8)
    ones2 = p.bind(pre + "o2", add(mul(cl.onesI, bn), cl.onesI))       # sum of B^c, c < 1024
    bias = p.bind(pre + "bias", mul(ones2, I(1 << 39)))

    def sqnorm(tag, xi):
        rv = p.bind(pre + tag + "r", shl(i2le(I(W * 512), xi), I(-24)))
        rs = p.bind(pre + tag + "s", ort(shl(andt(rv, lo8), I(8)), andt(shl(rv, I(-8)), lo8)))
        prod = mul(sub(xi, cl.const(6144)), sub(b2i(rs), cl.const(6144)))
        allb = i2b(I(2 * W * 512), add(prod, bias))
        return sub(b2i(sl(I(W * 512), I(W), allb)), I(1 << 39))
    n1 = p.bind(pre + "n1", sqnorm("a", yi))
    n2 = p.bind(pre + "n2", sqnorm("b", s2i))
    p.check(lei(add(n1, n2), I(BOUND)))
