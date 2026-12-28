"""The public key of FN-DSA-512 (h in NTT form, 14-bit little-endian) to h in natural order,
as 512 cells of 40 bits, on chain. Arithmetic as in intt_model.py (a group convolution of
the input in log order, after the approach of the logicalmechanism ML-DSA entry of the
improve.blue challenges); the code here is written from the model.

Steps: decode the 896-byte payload to 16-bit cells and check every value < q; permute to log
order; dilate to 40-bit cells; per character, eight levels of one multiplication and two
reductions modulo B^n +- 1; assemble the outputs; reduce mod q; contract to 16 bits;
negate the outputs that stand for -h[j]; permute to natural order; dilate to 40 bits.
"""
import intt_model as M
import perm
import simd
from prog import Prog, Cells, reduce_q, Q
from uplcb import *

N = 512
W = 5                      # bytes per 40-bit cell
B = 1 << 40
BIASQ = Q * -(-(1 << 38) // Q)      # multiple of q above every level output


def out_layout():
    """For each 16-bit cell position p of the assembled output (before the final
    permutation): (j, negate). Positions 0..254 H0, 255 j=0, 256..510 H1, 511 j=256."""
    lay = [None] * N
    off = 0
    for v in range(8):
        n = 128 >> v
        for i in range(n):
            tp = n - 1 - i
            for sp, base in ((0, 0), (1, 256)):
                lay[base + off + i] = M.out_index(v, sp, tp)
        off += n
    assert off == 255
    lay[255] = (0, False)
    lay[511] = (256, False)
    assert sorted(j for j, _ in lay) == list(range(N))
    return lay


def kernel_bytes():
    """K+ levels 0..7 then K- levels 0..7, 16-bit cells, each level in slot layout; 2 pad."""
    cells = []
    for chi in (1, -1):
        for v in range(8):
            k = M.kernel(v, chi)
            cells += list(reversed(k))
    cells += [0, 0]
    assert len(cells) == N
    return b"".join(c.to_bytes(2, "big") for c in cells)


def kernel_offset(chi, v):
    return (0 if chi == 1 else 255) + sum(128 >> u for u in range(v))


def networks():
    """Stages of the input and output permutations (16-bit cells, byte positions)."""
    # input: cell p holds hhat[511 - p]; wanted: cell p holds x[511 - p], x[i] = hhat[IN_SRC[i]]
    src_in = [511 - M.IN_SRC[511 - d] for d in range(N)]
    lay = out_layout()
    pos = {j: p for p, (j, _) in enumerate(lay)}
    src_out = [pos[511 - d] for d in range(N)]
    return (perm.drop_empty(perm.benes(src_in)), perm.drop_empty(perm.benes(src_out)), lay)


def neg_stage(lay):
    """A pseudo-stage whose expanded mask selects the cells to negate."""
    return (0, {p for p, (_, neg) in enumerate(lay) if neg})


def build(p, payload, pre="n"):
    """Bindings on p; payload is the term of the 896 key bytes after the header. Returns the
    names of (h as 40-bit cell bytes, h as integer). Fails the script when a key value >= q."""
    st_in, st_out, lay = networks()
    neg = neg_stage(lay)
    stages = st_in + st_out + [neg]
    G = len(stages)
    ctrl = perm.control_string(stages)
    p.bind("pSeed", perm.seed_pattern(max(1024 * G, 32768)))
    p.bind("pSwap", perm.swap_fn())
    mb, masks = perm.uplc_masks(BS(ctrl), G, prefix=pre + "P")
    for name, term in mb:
        p.bind(name, term)

    # dilation masks: 14 -> 16 bits and 16 -> 40 bits, 512 cells
    m1416 = [p.bind(f"{pre}a{Bk}", t) for Bk, t in simd.dilate_masks(N, 14, 16)]
    m1640 = [p.bind(f"{pre}c{Bk}", t) for Bk, t in simd.dilate_masks(N, 16, 40)]

    def dil(src, a, b, masks_, tag):
        if b > 16:
            src = cat(src, rep(I(N * (b - 16) // 8), I(0)))
        binds, name = simd.dilate(src, N, a, b, masks_, pre + tag)
        for nm, t in binds:
            p.bind(nm, t)
        return name

    kin = p.bind(pre + "kin", cat(i2b(I(896), le2i(payload)), rep(I(128), I(0))))
    k16 = dil(kin, 14, 16, m1416, "k")
    one16 = p.bind(pre + "one16", shl(sl(I(0), I(1024), "pSeed"), I(-15)))
    rng = p.bind(pre + "rng", i2b(I(1024), add(b2i(k16), mul(b2i(one16), I((1 << 15) - Q)))))
    p.check(eqi(popc(andt(rng, sl(I(0), I(1024), "pSeed"))), I(0)))

    def network(x, sts, first):
        for g, (b, S) in enumerate(sts):
            x = ap("pSwap", sl(I(1024 * (first + g)), I(1024), masks), I(16 << b), x)
        return x

    klog = p.bind(pre + "klog", network(k16, st_in, 0))
    kx = dil(klog, 16, 40, m1640, "x")
    x1 = p.bind(pre + "X1", b2i(sl(I(0), I(1280), kx)))
    x0 = p.bind(pre + "X0", b2i(sl(I(1280), I(1280), kx)))
    kk = p.bind(pre + "kc", BS(kernel_bytes()))
    kd = dil(kk, 16, 40, m1640, "q")

    cl = Cells(p, pre + "C", N, W)
    # modulus constants per level: B^n + 1 and B^n - 1
    mp, mm, bo = {}, {}, {}
    for v in range(8):
        n = 128 >> v
        mp[v] = p.bind(f"{pre}mp{v}", b2i(cons(I(1), cat(rep(I(W * n - 1), I(0)), BS("01")))))
        mm[v] = p.bind(f"{pre}mm{v}", sub(mp[v], I(2)))
        bo[v] = p.bind(f"{pre}bo{v}", mul(b2i(sl(I(W * (N - n)), I(W * n), cl.ones)), I(BIASQ)))
    outs = {}
    tots = {}
    for chi, tag in ((1, "p"), (-1, "m")):
        s = p.bind(f"{pre}s{tag}", add(x0, x1) if chi == 1 else sub(x0, x1))
        parts = []
        for v in range(8):
            n = 128 >> v
            off = kernel_offset(chi, v)
            K = b2i(sl(I(W * off), I(W * n), kd))
            prod = p.bind(f"{pre}r{tag}{v}", mod(add(mul(s, K), bo[v]), mp[v]))
            parts.append(i2b(I(W * n), prod))
            if v < 7:
                s = p.bind(f"{pre}f{tag}{v}", mod(s, mm[v]))
        tots[tag] = p.bind(f"{pre}t{tag}", sub(mod(add(s, I(1 << 30)), I(B - 1)), I(1 << 30)))
        t = parts[-1]
        for x in reversed(parts[:-1]):
            t = cat(x, t)
        outs[tag] = p.bind(f"{pre}S{tag}", b2i(t))
    inv512 = pow(512, -1, Q)
    c0 = mod(mul(tots["p"], I(inv512)), I(Q))
    c256 = mod(mul(tots["m"], I(pow(M.PSI, (-256) % 1024, Q) * inv512 % Q)), I(Q))
    bias255 = mul(b2i(sl(I(W), I(W * 255), cl.ones)), I(BIASQ))
    h0 = i2b(I(W * 255), add(outs["p"], outs["m"]))
    h1 = i2b(I(W * 255), add(sub(outs["p"], outs["m"]), bias255))
    fb = p.bind(pre + "F", cat(h0, cat(i2b(I(W), c0), cat(h1, i2b(I(W), c256)))))
    fi = p.bind(pre + "Fi", b2i(fb))
    # every assembled cell is below 2^40: H0 < 2 BIASQ + 2^38, H1 < 2 BIASQ, totals < q
    ri, rb = reduce_q(cl, pre + "R", fi, fb, B, 40, full=False)
    # 40 -> 16 bits
    cb, r16 = simd.contract(rb, N, 16, 40, m1640, pre + "y")
    for nm, t in cb:
        p.bind(nm, t)
    r16 = p.bind(pre + "r16", sl(I(0), I(1024), r16))
    negv = p.bind(pre + "nv", i2b(I(1024), sub(mul(b2i(one16), I(2 * Q)), b2i(r16))))
    negm = sl(I(1024 * (G - 1)), I(1024), masks)
    sel = p.bind(pre + "sel", xort(r16, andt(xort(r16, negv), negm)))
    hn = p.bind(pre + "hn", network(sel, st_out, len(st_in)))
    hx = dil(hn, 16, 40, m1640, "h")
    hi = p.bind(pre + "hI", b2i(hx))
    build.masks1640 = m1640
    build.cells = cl
    return hx, hi, hn
