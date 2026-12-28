# SPDX-License-Identifier: Apache-2.0
"""FN-DSA-512 verification as go-fn-dsa v0.3.0 computes it, in plain Python (standard library only).

Written from go-fn-dsa v0.3.0 (fndsa/vrfy.go verify_inner, util.go ComputeMu / hash_to_point,
codec.go modq_decode / comp_decode, mq.go NTT and norms), the library quantum-dingo's nodes call
for FN-DSA-512 witnesses (gouroboros kes/leaf.go Verify: fndsa.Verify(vk, DOMAIN_NONE, 0, msg, sig)).

It also has the encoders and the transforms the case generator needs. Prototype, not audited.
"""
import hashlib

Q = 12289
N = 512
LOGN = 9
BINF = 840
BOUND = 34034726
KEY_SIZE = 897
SIG_SIZE = 666
NONCE = 40


def shake(data, n):
    return hashlib.shake_256(data).digest(n)


def rev10(k):
    return int(f"{k:010b}"[::-1], 2)


G = 7  # a primitive 2048th root of unity mod q (mq.go's tables, checked below)
assert pow(G, 1024, Q) == Q - 1
ZETA = [pow(G, rev10(k), Q) for k in range(1024)]
IZETA = [pow(pow(G, -1, Q), rev10(k), Q) for k in range(1024)]
HALF = (Q + 1) // 2


def ntt(a):
    """go-fn-dsa mqpoly_int_to_ntt (mq.go:140-163) in plain representation."""
    a = list(a)
    t = N
    for lm in range(LOGN):
        m = 1 << lm
        ht = t >> 1
        j0 = 0
        for i in range(m):
            s = ZETA[i + m]
            for j in range(ht):
                x1 = a[j0 + j]
                x2 = a[j0 + j + ht] * s % Q
                a[j0 + j] = (x1 + x2) % Q
                a[j0 + j + ht] = (x1 - x2) % Q
            j0 += t
        t = ht
    return a


def intt(a):
    """go-fn-dsa mqpoly_ntt_to_int (mq.go:166-189) in plain representation."""
    a = list(a)
    t = 1
    for lm in range(LOGN):
        hm = 1 << (LOGN - 1 - lm)
        dt = t << 1
        j0 = 0
        for i in range(hm):
            s = IZETA[i + hm]
            for j in range(t):
                x1 = a[j0 + j]
                x2 = a[j0 + j + t]
                a[j0 + j] = (x1 + x2) * HALF % Q
                a[j0 + j + t] = (x1 - x2) * s % Q * HALF % Q
            j0 += dt
        t = dt
    return a


def mul_ring(a, b):
    """a*b mod (x^512 + 1, q), schoolbook (for cross-checks)."""
    r = [0] * N
    for i, x in enumerate(a):
        if x == 0:
            continue
        for j, y in enumerate(b):
            k = i + j
            if k < N:
                r[k] += x * y
            else:
                r[k - N] -= x * y
    return [v % Q for v in r]


def modq_decode(src):
    """codec.go:105-131: 14 bits a value, little-endian; None if a value is >= q."""
    x = int.from_bytes(src[:896], "little")
    h = [(x >> (14 * i)) & 0x3FFF for i in range(N)]
    return None if any(v >= Q for v in h) else h


def modq_encode(h):
    x = 0
    for i, v in enumerate(h):
        assert 0 <= v < 1 << 14
        x |= v << (14 * i)
    return x.to_bytes(896, "little")


def comp_decode(src):
    """codec.go:204-263 with the reads bounded by the slice (a value that needs a bit past the end is
    invalid). Bits are read from the least significant bit of each byte. Per value: a sign bit, 7 low
    bits of the magnitude (least significant first), then the high part in unary (zeros ended by a 1).
    Valid: magnitude <= 840, no minus zero, all remaining bits zero. Returns the list or None."""
    nbits = 8 * len(src)
    x = int.from_bytes(src, "little")
    bit = lambda p: (x >> p) & 1
    p = 0
    out = []
    for _ in range(N):
        if p + 8 > nbits:
            return None
        s = bit(p)
        m = (x >> (p + 1)) & 0x7F
        p += 8
        z = 0
        while True:
            if p >= nbits:
                return None
            if bit(p):
                break
            z += 1
            p += 1
            if z > 6:
                return None  # magnitude >= 7 * 128 > 840
        p += 1
        m += z << 7
        if m > BINF:
            return None
        if s and m == 0:
            return None
        out.append(-m if s else m)
    if p < nbits and (x >> p) != 0:
        return None
    return out


def comp_bits(s):
    """The bit string (list of 0/1, in stream order) that comp_encode writes for s, no padding."""
    bits = []
    for v in s:
        w = abs(v)
        bits.append(1 if v < 0 else 0)
        bits.extend(((w & 0x7F) >> k) & 1 for k in range(7))
        bits.extend([0] * (w >> 7))
        bits.append(1)
    return bits


def pack_bits(bits, length):
    """Bits in stream order into `length` bytes, least significant bit first, zero padded; None if over."""
    if len(bits) > 8 * length:
        return None
    x = 0
    for i, b in enumerate(bits):
        x |= b << i
    return x.to_bytes(length, "little")


def comp_encode(s, length=SIG_SIZE - 1 - NONCE):
    """codec.go:144-189: None if a value is outside [-840, 840] or the encoding does not fit."""
    if any(abs(v) > BINF for v in s):
        return None
    return pack_bits(comp_bits(s), length)


def hash_to_point(seed):
    """util.go:183-201: SHAKE256(seed), 16-bit little-endian values, kept below 5q, reduced mod q."""
    n = 1536
    while True:
        st = shake(seed, n)
        c = []
        for k in range(0, n, 2):
            w = st[k] | (st[k + 1] << 8)
            if w < 5 * Q:
                c.append(w % Q)
                if len(c) == N:
                    return c
        n *= 2


def h2p_stats(seed):
    """(number of 136-byte SHAKE256 output blocks read, number of rejected values) for hash_to_point."""
    st = shake(seed, 136 * 20)
    kept = rej = 0
    k = 0
    while kept < N:
        w = st[k] | (st[k + 1] << 8)
        if w < 5 * Q:
            kept += 1
        else:
            rej += 1
        k += 2
    return (k + 135) // 136, rej


def hashed_key(pk):
    return shake(pk, 64)


def compute_mu(pk, prefix, msg):
    """util.go:65-118: SHAKE256(SHAKE256(vk)[64] || prefix || msg)[64]. Pure, empty context:
    prefix = 00 00 (no pre-hash, context length 0, empty context, empty OID)."""
    return shake(hashed_key(pk) + prefix + msg, 64)


PURE = b"\x00\x00"


def centred(x):
    return x - Q if x > (Q - 1) // 2 else x


def verify_mu(pk, mu, sig, why=False):
    """verify_inner (vrfy.go:47-121) from the message representative on."""
    def no(r):
        return (False, r) if why else False
    if len(pk) != KEY_SIZE or len(sig) != SIG_SIZE:
        return no("size")
    if pk[0] != 0x09 or sig[0] != 0x39:
        return no("header")
    h_ntt = modq_decode(pk[1:])
    if h_ntt is None:
        return no("key-range")
    s2 = comp_decode(sig[1 + NONCE:])
    if s2 is None:
        return no("s2-encoding")
    nonce = sig[1:1 + NONCE]
    s2h = intt([x * y % Q for x, y in zip(ntt([v % Q for v in s2]), h_ntt)])
    c = hash_to_point(nonce + mu)
    s1 = [centred((ci - ri) % Q) for ci, ri in zip(c, s2h)]
    n2 = sum(v * v for v in s2)
    if n2 == 0:
        return no("s2-zero")
    if any(abs(v) > BINF for v in s1):
        return no("s1-range")
    n1 = sum(v * v for v in s1)
    if n1 + n2 > BOUND:
        return no("norm")
    return (True, "ok") if why else True


def verify(pk, msg, sig, prefix=PURE, why=False):
    if len(pk) != KEY_SIZE or len(sig) != SIG_SIZE:
        return (False, "size") if why else False
    if pk[0] != 0x09 or sig[0] != 0x39:
        return (False, "header") if why else False
    return verify_mu(pk, compute_mu(pk, prefix, msg), sig, why)


def s1_of(pk, mu, sig):
    """s1 (centred) and s2 of a well-formed (pk, sig), for building edge cases."""
    h_ntt = modq_decode(pk[1:])
    s2 = comp_decode(sig[1 + NONCE:])
    nonce = sig[1:1 + NONCE]
    s2h = intt([x * y % Q for x, y in zip(ntt([v % Q for v in s2]), h_ntt)])
    c = hash_to_point(nonce + mu)
    return [centred((ci - ri) % Q) for ci, ri in zip(c, s2h)], s2


def key_for(s1, s2, c):
    """h = (c - s1) / s2 in Z_q[x]/(x^512+1), as go-fn-dsa's 897-byte key (h in its NTT form);
    None when s2 is not invertible."""
    s2n = ntt([v % Q for v in s2])
    if any(v == 0 for v in s2n):
        return None
    tn = ntt([(ci - si) % Q for ci, si in zip(c, s1)])
    hn = [t * pow(s, -1, Q) % Q for t, s in zip(tn, s2n)]
    return bytes([0x09]) + modq_encode(hn)


def self_test():
    import random
    r = random.Random(1)
    a = [r.randrange(Q) for _ in range(N)]
    b = [r.randrange(Q) for _ in range(N)]
    assert intt(ntt(a)) == a
    ab = intt([x * y % Q for x, y in zip(ntt(a), ntt(b))])
    assert ab == mul_ring(a, b)
    s = [r.randrange(-BINF, BINF + 1) for _ in range(N)]
    s = [v if v else 1 for v in s][:N]
    s = [r.choice([-1, 1]) * r.randrange(0, 200) for _ in range(N)]
    enc = comp_encode(s)
    if enc is not None:
        dec = comp_decode(enc)
        assert dec == [v for v in s], "round trip"
    print("self test ok")


if __name__ == "__main__":
    self_test()
