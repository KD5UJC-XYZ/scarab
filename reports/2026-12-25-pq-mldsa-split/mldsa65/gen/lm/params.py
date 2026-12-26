"""Parameter set of the generated verifier (added 2026-12-25 for the ML-DSA-65 measurement).

MLDSA_PARAM=44 (default) or 65. MLDSA_TR=datum: the first argument is the datum Constr 0 [B pk, B tr] and
tr = SHAKE256(pk, 64) is taken from it (the 2026-12-24 A1 prototype's trim); otherwise the first argument is B pk
and tr is computed. With MLDSA_PARAM=44 and tr computed, the generator writes logicalmechanism-try-20261210's
program unchanged (checked byte for byte)."""
import os

SET = os.environ.get("MLDSA_PARAM", "44")
TR_DATUM = os.environ.get("MLDSA_TR", "") == "datum"
Q = 8380417
if SET == "44":
    K, L, TAU, GAMMA1, GAMMA2, BETA, OMEGA, LAMBDA = 4, 4, 39, 1 << 17, (Q - 1) // 88, 78, 80, 128
elif SET == "65":
    K, L, TAU, GAMMA1, GAMMA2, BETA, OMEGA, LAMBDA = 6, 5, 49, 1 << 19, (Q - 1) // 32, 196, 55, 192
else:
    raise SystemExit(f"MLDSA_PARAM={SET}: 44 or 65")
CT = LAMBDA // 4                      # bytes of c~: 32, 48
ZBITS = GAMMA1.bit_length()           # 18, 20 bits per coefficient of z
ZPOLY = 32 * ZBITS                    # 576, 640 bytes per polynomial of z
M1 = (Q - 1) // (2 * GAMMA2)          # 44, 16 values of w1
W1BITS = (M1 - 1).bit_length()        # 6, 4
NA = K * L                            # polynomials of A: 16, 30
PK_LEN = 32 + 320 * K                 # 1312, 1952
SIG_LEN = CT + L * ZPOLY + OMEGA + K  # 2420, 3309
HINT_OFF = CT + L * ZPOLY             # 2336, 3248
W = NA + 2                            # states of the wide Keccak batch: 18, 32
NCOEF = 256 * K                       # coefficients of w: 1024, 1536


def pow2ceil(n):
    p = 1
    while p < n:
        p *= 2
    return p
