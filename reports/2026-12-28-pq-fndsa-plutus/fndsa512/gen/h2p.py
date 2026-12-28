"""hash_to_point of go-fn-dsa v0.3.0 (fndsa/util.go:183-201) on chain: SHAKE256(nonce || mu)
read as 16-bit little-endian words; a word w is kept when w < 61445 (5 q) and then reduced
mod q; the first 512 kept words are c.

Eight output blocks are always needed (seven give 476 words); one more is squeezed while
fewer than 512 words are kept. The kept words are moved to the front by a compaction: a
kept word with g rejected words before it moves g cells left, in steps of 2^k for the bits
k of g, with g carried along (the moves keep the order and never collide, because g never
decreases along the kept words and grows by at most the gap between them).
"""
import simd
from prog import Cells, reduce_q, Q
from uplcb import *

ACCEPT = 5 * Q
MAXB = 15                 # blocks the length patterns cover (every tested 14-block case exceeded the budget)


def build(p, seed, pre="h", out=None):
    """Bindings on p; seed: term of nonce || mu (104 bytes). Needs pSeed (>= 32 KB), the
    Keccak definitions and kOutM. Returns (bytes, int) names of c as 512 40-bit cells in slot
    layout, values in [0, q).

    out(m, a) is a test hook: the term of the next 136 output bytes, from the m481 form m of
    the state and the term a of the bytes squeezed so far (None for the first block). None,
    the default, is SHAKE256's own output, kOutM(m)."""
    kout = out or (lambda m, a: ap("kOutM", m))
    LP = 136 * MAXB + 8
    p8 = p.bind(pre + "p8", sl(I(0), I(LP), "pSeed"))
    o16 = p.bind(pre + "o16", shl(p8, I(-15)))
    ff = p.bind(pre + "ff", ort(p8, shl(p8, I(-1))))
    ff = p.bind(pre + "ff2", ort(ff, shl(ff, I(-2))))
    ff = p.bind(pre + "ff4", ort(ff, shl(ff, I(-4))))          # ff00 ...
    lo = p.bind(pre + "lo", comp(ff))                           # 00ff ...
    hi7 = p.bind(pre + "h7", comp(p8))                          # 7fff ...

    # rejected-word flags (bit 15 of each cell) of raw little-endian words X of n bytes
    rej = lam(["hX", "hN"], lets([
        ("hS", ort(shl(andt("hX", sl(I(0), "hN", ff)), I(-8)), shl(andt("hX", sl(I(0), "hN", lo)), I(8)))),
        ("hT", i2b("hN", add(b2i(andt("hS", sl(I(0), "hN", hi7))),
                             mul(b2i(sl(I(0), "hN", o16)), I((1 << 15) - (ACCEPT - (1 << 15))))))),
    ], andt(andt("hS", "hT"), sl(I(0), "hN", p8))))
    p.bind(pre + "Rej", rej)
    rejc = lambda x, n: popc(ap(pre + "Rej", x, n))

    # blocks: the m481 form of the last state read and the bytes so far
    more = lam(["hs", "hM", "hA", "hK"],
               iff(eqi("hK", I(0)), constr(0, "hM", "hA"),
                   let("hM2", ap("m481", ap("m523", "hM")),
                       ap("hs", "hs", "hM2", cat("hA", kout("hM2", "hA")), sub("hK", I(1))))))
    p.bind(pre + "More", more)
    m1 = p.bind(pre + "M1", ap("m481", ap("kAbsorb", seed)))
    r8 = p.bind(pre + "r8", ap(pre + "More", pre + "More", m1, kout(m1, None), I(7)))
    # while fewer than 512 kept: one more block
    grow = lam(["hg", "hR"], case("hR", lam(["hM", "hA"], lets([
        ("hL", ln("hA"))],
        iff(lei(I(512 * 2), sub("hL", mul(I(2), rejc("hA", "hL")))), "hA",
            iff(lti("hL", I(136 * MAXB)),
                ap("hg", "hg", ap(pre + "More", pre + "More", "hM", "hA", I(1))),
                ERROR))))))
    O = p.bind(pre + "O", ap(lam("hg", ap("hg", "hg", r8)), grow))
    n = p.bind(pre + "n", ln(O))
    rb = p.bind(pre + "rb", ap(pre + "Rej", O, n))
    tot = p.bind(pre + "tot", popc(rb))
    onesn = p.bind(pre + "on", sl(I(0), n, o16))
    r0 = p.bind(pre + "r0", b2i(shl(rb, I(-15))))
    acc = p.bind(pre + "acc", comp(i2b(n, mul(r0, I(0xFFFF)))))
    # g_t = rejected words before t = tot - (rejected words at or after t)
    onesi = p.bind(pre + "oi", b2i(onesn))
    suf = mod(mul(r0, onesi), b2i(cons(I(1), rep(n, I(0)))))
    g0 = p.bind(pre + "g0", andt(i2b(n, sub(mul(onesi, tot), suf)), acc))
    d0 = p.bind(pre + "d0", andt(O, acc))
    step = lam(["hc", "hD", "hG", "hP", "hk"],
               iff(lti(tot, "hP"), "hD", lets([
                   ("hB", andt(shl("hG", sub(I(0), "hk")), onesn)),
                   ("hm", i2b(n, mul(b2i("hB"), I(0xFFFF)))),
                   ("hAD", andt("hD", "hm")),
                   ("hAG", andt("hG", "hm")),
                   ("hSh", mul(I(16), "hP"))],
                   ap("hc", "hc",
                      ort(xort("hD", "hAD"), shl("hAD", "hSh")),
                      ort(xort("hG", "hAG"), shl("hAG", "hSh")),
                      mul(I(2), "hP"), add("hk", I(1))))))
    dc = p.bind(pre + "dc", ap(lam("hc", ap("hc", "hc", d0, g0, I(1), I(0))), step))
    # first 512 kept words, byte-reversed: big-endian values in slot layout
    c16 = p.bind(pre + "c16", i2le(I(1024), b2i(sl(I(0), I(1024), dc))))
    return c16


def finish(p, c16, m1640, cl, pre="h"):
    """c16 (16-bit cells, values < 61445) to 40-bit cells reduced mod q."""
    binds, name = simd.dilate(cat(c16, rep(I(1536), I(0))), 512, 16, 40, m1640, pre + "x")
    for nm, t in binds:
        p.bind(nm, t)
    ci = p.bind(pre + "ci", b2i(name))
    return reduce_q(cl, pre + "R", ci, name, ACCEPT, 16, full=True)
