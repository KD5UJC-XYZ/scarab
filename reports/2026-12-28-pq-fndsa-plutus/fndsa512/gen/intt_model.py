"""Plain model of the inverse NTT of an FN-DSA-512 public key as a group convolution.

go-fn-dsa stores h in NTT form: key index k holds h(psi^e), e = 2 rev9(k) + 1, psi = 49 a
primitive 1024th root of unity mod q = 12289. The odd residues mod 1024 are the group
{(-1)^s 5^t : s in {0,1}, t in [0,256)}. In "log order" input slot 256 s + t holds the
value at exponent (-1)^s 5^(-t). With x_chi = slots(s=0) + chi slots(s=1), chi = +-1:

  level v = 0..7 (n = 128 >> v): G = (fold of x_chi to 2n values) mod (T^n + 1),
  A_chi = G * kernel_chi,v mod (T^n + 1)   (negacyclic, length n)
  H(s', t') = A_+(t') + (-1)^s' A_-(t')    for j = 2^v (-1)^s' 5^t' mod 1024

and the two values j = 0 (sum of everything) and j = 256 (i^-1 times the chi = -1 sum).
Kernels carry the factors 1/2 and 1/512. j >= 512 stands for -h[j - 512].
The arithmetic below works on packed integers exactly as the script does: base B = 2^40,
"fold" is s mod (B^n - 1), "difference" is implicit in s mod (B^n + 1).
"""
import random
import sys
import os

sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "ref"))

Q = 12289
PSI = 49
N = 512
W = 40
B = 1 << W
BIAS = 1 << 38
INV2_512 = pow(2 * 512, -1, Q)
SUMBIAS = 1 << 30


def rev9(k):
    return int(f"{k:09b}"[::-1], 2)


def key_exponent(k):
    return 2 * rev9(k) + 1


def log_exponent(s, t):
    return (pow(5, (-t) % 256, 1024) * (1 if s == 0 else -1)) % 1024


# input permutation: log slot 256 s + t takes key index IN_SRC[256 s + t]
_exp_to_key = {key_exponent(k): k for k in range(N)}
IN_SRC = [_exp_to_key[log_exponent(s, t)] for s in (0, 1) for t in range(256)]
assert sorted(IN_SRC) == list(range(N))


def kernel(v, chi):
    """Kernel of level v (n = 128 >> v values) for character chi, with 1/(2*512) folded in.
    For the input in log order the level product is a plain negacyclic convolution:
    A(t') = sum_tau G(tau) K(tau + t'), K(sigma) = psi_v^(-5^sigma) + chi psi_v^(5^sigma),
    psi_v = psi^(2^v); the reversed input order turns the correlation into a convolution."""
    n = 128 >> v
    m = 1 << (10 - v)
    pv = pow(PSI, 1 << v, Q)
    out = []
    for sigma in range(n):
        e = pow(5, sigma, m)
        val = pow(pv, (-e) % m, Q) + chi * pow(pv, e % m, Q)
        out.append(val * INV2_512 % Q)
    return out


def out_index(v, sp, tp):
    """(coefficient index j < 512, negate?) for output slot t' of level v, character sum s'."""
    m = 1 << (10 - v)
    u = (pow(5, tp, m) * (1 if sp == 0 else -1)) % m
    j = (u << v) % 1024
    return (j, False) if j < 512 else (j - 512, True)


def pack(vals):
    return sum(x * B ** i for i, x in enumerate(vals))


def digits(x, n):
    return [(x >> (W * i)) & (B - 1) for i in range(n)]


def intt_packed(hhat):
    """Return h (list of 512 values in [0, q)) computed with the packed arithmetic."""
    x = [hhat[IN_SRC[i]] for i in range(N)]
    X0, X1 = pack(x[:256]), pack(x[256:])
    outputs = {}          # j -> value mod q (with sign applied)
    for chi in (1, -1):
        s = X0 + chi * X1                      # 256 slots, signed digits
        res = []
        for v in range(8):
            n = 128 >> v
            K = pack(kernel(v, chi))
            ones = pack([1] * n)
            prod = (s * K + BIAS * ones) % (B ** n + 1)
            res.append([d - BIAS for d in digits(prod, n)])
            if v < 7:
                s = s % (B ** n - 1)           # fold: next level input (2 * (n/2) slots)
        # the full sum of the 256 slots (|sum| < 2^23), recovered exactly with a bias
        total = (s + SUMBIAS) % (B - 1) - SUMBIAS
        res.append(total)
        outputs[chi] = res
    h = [None] * N
    for v in range(8):
        n = 128 >> v
        for tp in range(n):
            ap, am = outputs[1][v][tp], outputs[-1][v][tp]
            for sp, val in ((0, ap + am), (1, ap - am)):
                j, neg = out_index(v, sp, tp)
                assert h[j] is None
                h[j] = (-val if neg else val) % Q
    # j = 0: sum of all inputs / 512; j = 256: i^-1 (chi=-1 sum) / 512, i = psi^256
    tot_p, tot_m = outputs[1][8], outputs[-1][8]
    inv512 = pow(512, -1, Q)
    h[0] = tot_p * inv512 % Q
    h[256] = tot_m * pow(PSI, (-256) % 1024, Q) * inv512 % Q
    assert all(x is not None for x in h)
    return h


def self_test(trials=20):
    import fndsa_ref as F
    r = random.Random(5)
    for _ in range(trials):
        h = [r.randrange(Q) for _ in range(N)]
        hh = F.ntt(h)
        assert intt_packed(hh) == h
    print("intt model ok")


if __name__ == "__main__":
    self_test()
