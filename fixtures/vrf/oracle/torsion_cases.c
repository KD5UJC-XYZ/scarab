/* SPDX-License-Identifier: Apache-2.0 */
/*
 * Makes the draft-03 VRF proofs of ../torsion.tsv, whose public key, Gamma or both have a component of
 * small order, and the pinned libsodium's verdict on each (../torsion-results.tsv). Only the library's
 * public functions are called. Everything is derived from fixed labels, so a run repeats byte for byte;
 * the scalars it proves with are throwaway values anyone can recompute, no key of anybody's.
 *
 * T_i = [i]E for a fixed point E of order 8, so T_4 has order 2, T_2 and T_6 order 4, the odd ones
 * order 8. With x and k scalars and H the hash to curve of the key and alpha:
 *   Y = [x]B + T_a, Gamma = [x]H + T_b, s = k + cx.
 * The library computes U = [-c mod L]Y + [s]B and V = [-c mod L]Gamma + [s]H (verify.c:86-90 at
 * dbb48cce5429cb6585c9034f002568964f1ce567). For c nonzero, as in every row, -c mod L is L - c, so
 * these are [k]B + [L - c]T_a and [k]H + [L - c]T_b. The
 * proof is made for a residue r of c modulo the larger order: the challenge is the hash of U and V
 * with the torsion part that r gives, k being drawn again until c has that residue.
 *   negated     the parts are [L - r]T_a and [L - r]T_b, what the library computes: it verifies.
 *   subtracted  the parts are [-r]T_a and [-r]T_b, what a verifier that subtracts [c]Y and [c]Gamma
 *               computes. They differ from the library's by [L]T, never the identity: it is refused.
 *
 * Usage: torsion_cases CASES RESULTS
 */
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sodium.h>

typedef unsigned char point[32];
typedef unsigned char scalar[32];

/* a point of order 8, from the library's small-order list (ed25519_ref10.c:1234-1239) */
static const point order8 = {
    0x26, 0xe8, 0x95, 0x8f, 0xc2, 0xb2, 0x27, 0xb0, 0x45, 0xc3, 0xf4, 0x89, 0xf2, 0xef, 0x98, 0xf0,
    0xd5, 0xdf, 0xac, 0x05, 0xd3, 0xc6, 0x33, 0x39, 0xb1, 0x38, 0x02, 0x88, 0x6d, 0x53, 0xfc, 0x05};
/* L modulo 8 */
enum { L8 = 5, TRIES = 4096 };

static point torsion[8];
static FILE *cases, *results;
static int accepted, refused;

static void need(int ok, const char *what) {
    if (!ok) {
        fprintf(stderr, "%s\n", what);
        exit(2);
    }
}
static int order(int i) { return i == 0 ? 1 : i == 4 ? 2 : i % 2 == 0 ? 4 : 8; }
static void add(point r, const point p, const point q) {
    need(crypto_core_ed25519_add(r, p, q) == 0, "add");
}
static void put(FILE *f, const unsigned char *b, size_t n) {
    for (size_t i = 0; i < n; i++) fprintf(f, "%02x", b[i]);
}
static void labelled(unsigned char out[64], const char *kind, const char *id, int i) {
    char label[160];
    int n = snprintf(label, sizeof label, "scarab fixtures/vrf torsion %s %s %d", kind, id, i);
    need(n > 0 && n < (int) sizeof label, "label");
    crypto_hash_sha512(out, (unsigned char *) label, (unsigned long long) n);
}
static void labelled_scalar(scalar out, const char *kind, const char *id, int i) {
    unsigned char h[64];
    labelled(h, kind, id, i);
    crypto_core_ed25519_scalar_reduce(out, h);
}
static void row(const char *id, const point y, const unsigned char pi[80], const unsigned char alpha[32],
                int expected) {
    unsigned char beta[64];
    int verified = crypto_vrf_ietfdraft03_verify(beta, y, pi, alpha, 32) == 0;
    if (verified != expected) {
        fprintf(stderr, "%s: the library's verdict is not the construction's\n", id);
        exit(1);
    }
    fprintf(cases, "%s\t", id);
    put(cases, y, 32);
    fputc('\t', cases);
    put(cases, pi, 80);
    fputc('\t', cases);
    put(cases, alpha, 32);
    fputc('\n', cases);
    fprintf(results, "%s\t%s", id, verified ? "VALID:" : "INVALID");
    if (verified) put(results, beta, 64);
    fputc('\n', results);
    if (verified) accepted++; else refused++;
}
/* H = the Elligator 2 map of SHA-512(4 || 1 || Y || alpha), bit 255 cleared (verify.c:74-83) */
static void hash_to_curve(point h, const point y, const unsigned char alpha[32]) {
    unsigned char in[66] = {4, 1}, r[64];
    memcpy(in + 2, y, 32);
    memcpy(in + 34, alpha, 32);
    crypto_hash_sha512(r, in, sizeof in);
    r[31] &= 0x7f;
    need(crypto_core_ed25519_from_uniform(h, r) == 0, "from_uniform");
}
/* m is the multiple of T_a and T_b in the transcript; gammaOnly leaves [x]H out of Gamma */
static void prove(const char *id, int a, int b, int r, int m, int modulus, int gammaOnly, int expected) {
    unsigned char alpha[64], pi[80];
    scalar x, k, c = {0}, s;
    point y, h, gamma, p;
    labelled_scalar(x, "key", "", 0);
    labelled(alpha, "alpha", id, 0);
    need(crypto_scalarmult_ed25519_base_noclamp(y, x) == 0, "key");
    if (a) add(y, y, torsion[a]);
    hash_to_curve(h, y, alpha);
    need(crypto_scalarmult_ed25519_noclamp(gamma, x, h) == 0, "gamma");
    if (gammaOnly) memcpy(gamma, torsion[b], 32);
    else if (b) add(gamma, gamma, torsion[b]);
    for (int i = 0; i < TRIES; i++) {
        unsigned char in[130] = {4, 2}, d[64];
        labelled_scalar(k, "nonce", id, i);
        memcpy(in + 2, h, 32);
        memcpy(in + 34, gamma, 32);
        need(crypto_scalarmult_ed25519_base_noclamp(p, k) == 0, "kB");
        if (a) add(p, p, torsion[(m * a) % 8]);
        memcpy(in + 66, p, 32);
        need(crypto_scalarmult_ed25519_noclamp(p, k, h) == 0, "kH");
        if (b) add(p, p, torsion[(m * b) % 8]);
        memcpy(in + 98, p, 32);
        crypto_hash_sha512(d, in, sizeof in);
        if (d[0] % modulus != r || sodium_is_zero(d, 16)) continue;
        memcpy(c, d, 16);
        crypto_core_ed25519_scalar_mul(s, c, x);
        crypto_core_ed25519_scalar_add(s, s, k);
        memcpy(pi, gamma, 32);
        memcpy(pi + 32, c, 16);
        memcpy(pi + 48, s, 32);
        row(id, y, pi, alpha, expected);
        return;
    }
    need(0, "no challenge of the residue");
}
static void both_forms(const char *part, int a, int b, int r, int modulus) {
    char id[96];
    snprintf(id, sizeof id, "%s/key-T%d/gamma-T%d/c%d-mod%d/negated", part, a, b, r, modulus);
    prove(id, a, b, r, (L8 + 8 - r) % 8, modulus, 0, 1);
    snprintf(id, sizeof id, "%s/key-T%d/gamma-T%d/c%d-mod%d/subtracted", part, a, b, r, modulus);
    prove(id, a, b, r, (8 - r) % 8, modulus, 0, 0);
}

int main(int argc, char **argv) {
    need(argc == 3, "usage: torsion_cases CASES RESULTS");
    need(sodium_init() >= 0, "sodium_init");
    need((cases = fopen(argv[1], "w")) != NULL && (results = fopen(argv[2], "w")) != NULL, "output");
    memset(torsion[0], 0, 32);
    torsion[0][0] = 1;
    for (int i = 1; i < 8; i++) add(torsion[i], torsion[i - 1], order8);
    point wrap;
    add(wrap, torsion[7], order8);
    need(memcmp(wrap, torsion[0], 32) == 0 && memcmp(torsion[4], torsion[0], 32) != 0, "order of E");

    for (int i = 0; i < 4; i++) {
        char id[96];
        snprintf(id, sizeof id, "control/%d", i);
        prove(id, 0, 0, 0, 0, 1, 0, 1);
    }
    for (int i = 1; i < 8; i++)
        for (int r = 0; r < order(i); r++) both_forms("key", i, 0, r, order(i));
    for (int i = 1; i < 8; i++)
        for (int r = 0; r < order(i); r++) both_forms("gamma", 0, i, r, order(i));
    /* every pair of points, the residues taken in turn */
    for (int a = 1, n = 0; a < 8; a++)
        for (int b = 1; b < 8; b++, n++) {
            int modulus = order(a) > order(b) ? order(a) : order(b);
            both_forms("both", a, b, n % modulus, modulus);
        }
    /* Gamma of small order alone, under a prime-order and a mixed-order key: V is [k + cx]H, not the
     * [k]H the challenge hashed, so none verifies. An accepted one would need a chosen 128-bit c. */
    for (int a = 0; a < 2; a++)
        for (int b = 0; b < 8; b++) {
            char id[96];
            snprintf(id, sizeof id, "small-gamma/key-T%d/gamma-T%d", a, b);
            prove(id, a, b, L8, 0, 8, 1, 0);
        }
    /* a key of small order is refused before the equation */
    for (int a = 0; a < 8; a++) {
        char id[96];
        unsigned char alpha[64], pi[80] = {0};
        snprintf(id, sizeof id, "small-key/key-T%d", a);
        labelled(alpha, "alpha", id, 0);
        /* the proof x = 0 makes: Gamma the identity, U = [k]B and V = [k]H, c congruent to L modulo 8 */
        point h, p;
        scalar k;
        hash_to_curve(h, torsion[a], alpha);
        int made = 0;
        for (int i = 0; i < TRIES && !made; i++) {
            unsigned char in[130] = {4, 2}, d[64];
            labelled_scalar(k, "nonce", id, i);
            memcpy(in + 2, h, 32);
            memcpy(in + 34, torsion[0], 32);
            need(crypto_scalarmult_ed25519_base_noclamp(p, k) == 0, "kB");
            memcpy(in + 66, p, 32);
            need(crypto_scalarmult_ed25519_noclamp(p, k, h) == 0, "kH");
            memcpy(in + 98, p, 32);
            crypto_hash_sha512(d, in, sizeof in);
            made = d[0] % 8 == L8;
            memcpy(pi, torsion[0], 32);
            memcpy(pi + 32, d, 16);
            memcpy(pi + 48, k, 32);
        }
        need(made, "no challenge of the residue");
        row(id, torsion[a], pi, alpha, 0);
    }
    need(fclose(cases) == 0 && fclose(results) == 0, "write");
    fprintf(stderr, "libsodium %s: %d verified, %d refused\n", sodium_version_string(), accepted, refused);
    return 0;
}
