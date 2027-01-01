/* SPDX-License-Identifier: Apache-2.0
 *
 * drive check <lib.so>...   every library against the first on random and edge operands
 * drive bench <seconds> <lib.so>...   the time of each operation, the libraries interleaved in one process;
 *                                     a line of JSON per library and operation, median and spread in ns
 */
#define _GNU_SOURCE
#include <dlfcn.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include "scarab_bls.h"

enum { MAXN = 800, POOL = 16, LIBS = 8 };
typedef struct {
  const char *name, *file;
  size_t s1, s2, sm;
#define F(r, n, ...) r (*n) (__VA_ARGS__);
#define ALL                                                                                                  \
  F(int, g1_uncompress, void *, const uint8_t *) F(int, g2_uncompress, void *, const uint8_t *)              \
  F(int, g1_compress, uint8_t *, const void *) F(int, g2_compress, uint8_t *, const void *)                  \
  F(int, g1_add, void *, const void *, const void *) F(int, g2_add, void *, const void *, const void *)      \
  F(int, g1_neg, void *, const void *) F(int, g2_neg, void *, const void *)                                  \
  F(int, g1_equal, const void *, const void *) F(int, g2_equal, const void *, const void *)                  \
  F(int, g1_mul, void *, const void *, const uint8_t *) F(int, g2_mul, void *, const void *, const uint8_t *)\
  F(int, g1_msm, void *, const void *, const uint8_t *, size_t)                                              \
  F(int, g2_msm, void *, const void *, const uint8_t *, size_t)                                              \
  F(int, g1_hash, void *, const uint8_t *, size_t, const uint8_t *, size_t)                                  \
  F(int, g2_hash, void *, const uint8_t *, size_t, const uint8_t *, size_t)                                  \
  F(int, miller, void *, const void *, const void *) F(int, ml_mul, void *, const void *, const void *)      \
  F(int, final_verify, const void *, const void *)
  ALL
#undef F
  uint8_t *p1, *p2, *ml, *same, *o; /* MAXN points of each group, POOL Miller results of two kinds, room for any output */
  uint8_t c1[POOL][48], c2[POOL][96];
} Lib;

static void die(const char *what, const char *of) { fprintf(stderr, "%s: %s\n", of, what); exit(2); }
static uint64_t state = 0x5ca1ab1e;
static uint64_t next(void) { /* splitmix64 */
  uint64_t z = (state += 0x9e3779b97f4a7c15u);
  z = (z ^ (z >> 30)) * 0xbf58476d1ce4e5b9u;
  z = (z ^ (z >> 27)) * 0x94d049bb133111ebu;
  return z ^ (z >> 31);
}
static uint8_t ks[MAXN * 32];
static uint8_t msg[256];
static const uint8_t dst[] = "SCARAB-BLS-BENCH-\x00\xff";
static size_t block(size_t n) { return (n + 63) / 64 * 64; }

static void load(Lib *l, const char *path) {
  void *h = dlopen(path, RTLD_NOW | RTLD_LOCAL);
  if (!h) die(dlerror(), path);
#define F(r, n, ...) if (!(*(void **)&l->n = dlsym(h, "sb_" #n))) die("no sb_" #n, path);
  ALL
#undef F
  int (*init)(void) = (int (*)(void))dlsym(h, "sb_init");
  const char *(*name)(void) = (const char *(*)(void))dlsym(h, "sb_name");
  void (*sizes)(size_t *) = (void (*)(size_t *))dlsym(h, "sb_sizes");
  if (!init || !name || !sizes || init()) die("init", path);
  size_t s[3];
  sizes(s);
  const char *slash = strrchr(path, '/');
  l->file = slash ? slash + 1 : path;
  l->name = name(); l->s1 = s[0]; l->s2 = s[1]; l->sm = s[2];
  l->p1 = aligned_alloc(64, block(MAXN * s[0]));
  l->p2 = aligned_alloc(64, block(MAXN * s[1]));
  l->ml = aligned_alloc(64, block(POOL * s[2]));
  l->o = aligned_alloc(64, 8192);
  for (int i = 0; i < MAXN; i++) { /* distinct points: sums of hashes, then running sums */
    uint8_t m[2] = {i >> 8, i};
    if (i < POOL) {
      /* a sum of two hashes: some libraries hash to a point with Z = 1, for which much is cheaper */
      uint8_t *x = l->o, *y = l->o + 2048;
      if (l->g1_hash(x, m, 2, dst, 19) || l->g1_hash(y, m, 1, dst, 19)) die("hash", path);
      l->g1_add(l->p1 + i * l->s1, x, y);
      if (l->g2_hash(x, m, 2, dst, 19) || l->g2_hash(y, m, 1, dst, 19)) die("hash", path);
      l->g2_add(l->p2 + i * l->s2, x, y);
      l->g1_compress(l->c1[i], l->p1 + i * l->s1);
      l->g2_compress(l->c2[i], l->p2 + i * l->s2);
    } else {
      l->g1_add(l->p1 + i * l->s1, l->p1 + (i - 1) * l->s1, l->p1 + (i - POOL) * l->s1);
      l->g2_add(l->p2 + i * l->s2, l->p2 + (i - 1) * l->s2, l->p2 + (i - POOL) * l->s2);
    }
  }
  /* ml[i] = (k P, Q) and same[i] = (P, k Q): one pairing, two Miller results, as a script's check has them */
  l->same = aligned_alloc(64, block(POOL * s[2]));
  for (int i = 0; i < POOL; i++) {
    const uint8_t *p = l->p1 + i * l->s1, *q = l->p2 + i * l->s2;
    l->g1_mul(l->o, p, ks + 32 * i);
    l->miller(l->ml + i * l->sm, l->o, q);
    l->g2_mul(l->o, q, ks + 32 * i);
    l->miller(l->same + i * l->sm, p, l->o);
  }
}

#define OPS                                                                                                  \
  O(g1_add, l->g1_add(l->o, A1, B1)) O(g1_neg, l->g1_neg(l->o, A1)) O(g1_equal, l->g1_equal(A1, A1))         \
  O(g1_compress, l->g1_compress(l->o, A1)) O(g1_uncompress, l->g1_uncompress(l->o, l->c1[i]))                \
  O(g1_mul, l->g1_mul(l->o, A1, ks + 32 * i)) O(g1_hash, l->g1_hash(l->o, msg, 32, dst, 19))                 \
  O(g1_msm_10, l->g1_msm(l->o, l->p1, ks, 10)) O(g1_msm_100, l->g1_msm(l->o, l->p1, ks, 100))                \
  O(g1_msm_780, l->g1_msm(l->o, l->p1, ks, 780))                                                             \
  O(g2_add, l->g2_add(l->o, A2, B2)) O(g2_neg, l->g2_neg(l->o, A2)) O(g2_equal, l->g2_equal(A2, A2))         \
  O(g2_compress, l->g2_compress(l->o, A2)) O(g2_uncompress, l->g2_uncompress(l->o, l->c2[i]))                \
  O(g2_mul, l->g2_mul(l->o, A2, ks + 32 * i)) O(g2_hash, l->g2_hash(l->o, msg, 32, dst, 19))                 \
  O(g2_msm_10, l->g2_msm(l->o, l->p2, ks, 10)) O(g2_msm_100, l->g2_msm(l->o, l->p2, ks, 100))                \
  O(g2_msm_280, l->g2_msm(l->o, l->p2, ks, 280))                                                             \
  O(miller, l->miller(l->o, A1, A2)) O(ml_mul, l->ml_mul(l->o, AM, BM)) O(final_verify, l->final_verify(AM, l->same + i * l->sm) == 1 ? 0 : SB_FAULT)
#define A1 (l->p1 + i * l->s1)
#define B1 (l->p1 + ((i + 5) % POOL) * l->s1)
#define A2 (l->p2 + i * l->s2)
#define B2 (l->p2 + ((i + 5) % POOL) * l->s2)
#define AM (l->ml + i * l->sm)
#define BM (l->ml + ((i + 5) % POOL) * l->sm)
enum {
#define O(n, e) OP_##n,
  OPS
#undef O
  NOPS
};
static const char *const names[] = {
#define O(n, e) #n,
    OPS
#undef O
};
static int once(Lib *l, int op, size_t i) {
  switch (op) {
#define O(n, e) case OP_##n: return e;
    OPS
#undef O
  }
  return SB_FAULT;
}
static double now(void) {
  struct timespec t;
  clock_gettime(CLOCK_MONOTONIC, &t);
  return t.tv_sec * 1e9 + t.tv_nsec;
}
static double batch(Lib *l, int op, size_t reps) {
  double t = now();
  for (size_t r = 0; r < reps; r++)
    if (once(l, op, r % POOL) < 0) die(names[op], l->name);
  return (now() - t) / reps;
}
static int ascending(const void *a, const void *b) {
  double x = *(const double *)a, y = *(const double *)b;
  return (x > y) - (x < y);
}

static void bench(Lib *ls, int n, double seconds) {
  enum { SAMPLES = 41 };
  static double t[LIBS][SAMPLES];
  for (int op = 0; op < NOPS; op++) {
    size_t reps[LIBS];
    for (int j = 0; j < n; j++) {
      size_t least = strstr(names[op], "msm") ? 1 : POOL; /* a sum does not go through the pool */
      batch(&ls[j], op, least);
      double one = batch(&ls[j], op, least);
      double share = seconds * 1e9 / NOPS / n / SAMPLES;
      reps[j] = one * least > share ? least : ((size_t)(share / one) + least) / least * least;
    }
    for (int s = 0; s < SAMPLES; s++)
      for (int j = 0; j < n; j++) { int k = (j + s) % n; t[k][s] = batch(&ls[k], op, reps[k]); }
    for (int j = 0; j < n; j++) {
      qsort(t[j], SAMPLES, sizeof(double), ascending);
      printf("{\"op\":\"%s\",\"lib\":\"%s\",\"ns\":%.1f,\"p10\":%.1f,\"p90\":%.1f,\"reps\":%zu}\n", names[op],
             ls[j].file, t[j][SAMPLES / 2], t[j][SAMPLES / 10], t[j][SAMPLES * 9 / 10], reps[j]);
    }
    fflush(stdout);
  }
}

/* ---- check ---- */
static int failures;
static void expect(int ok, const Lib *l, const char *what, int i) {
  if (!ok) { failures++; if (failures < 40) printf("FAIL %s: %s (%d)\n", l->name, what, i); }
}
static void hex(uint8_t *out, const char *s) { for (; *s; s += 2) sscanf(s, "%2hhx", out++); }

static void check(Lib *ls, int n) {
  Lib *r = &ls[0];
  uint8_t a[96], b[96], in[96];
  static uint8_t kz[MAXN * 32];
  for (int j = 0; j < n; j++) {
    Lib *l = &ls[j];
    uint8_t *u = aligned_alloc(64, 4096), *v = aligned_alloc(64, 4096), *w = aligned_alloc(64, 4096);
#define SAME(G, S, call, what, i)                                                                            \
  do {                                                                                                       \
    Lib *q = l; expect((q->call) == 0, l, what " refused", i); l->g##G##_compress(a, l->o);                   \
    q = r; (void)(q->call); r->g##G##_compress(b, r->o); expect(!memcmp(a, b, S), l, what, i);                \
  } while (0)
    for (int i = 0; i < 200; i++) {
      SAME(1, 48, g1_add(q->o, q->p1 + i * q->s1, q->p1 + (i * 7 % 200) * q->s1), "g1_add", i);
      SAME(2, 96, g2_add(q->o, q->p2 + i * q->s2, q->p2 + (i * 7 % 200) * q->s2), "g2_add", i);
      SAME(1, 48, g1_neg(q->o, q->p1 + i * q->s1), "g1_neg", i);
      SAME(2, 96, g2_neg(q->o, q->p2 + i * q->s2), "g2_neg", i);
      SAME(1, 48, g1_mul(q->o, q->p1 + i * q->s1, ks + 32 * i), "g1_mul", i);
      SAME(2, 96, g2_mul(q->o, q->p2 + i * q->s2, ks + 32 * i), "g2_mul", i);
      SAME(1, 48, g1_hash(q->o, msg, i, msg + 1, i), "g1_hash", i);
      SAME(2, 96, g2_hash(q->o, msg, i, msg + 1, i), "g2_hash", i);
    }
    SAME(1, 48, g1_hash(q->o, msg, 256, msg, 255), "g1_hash, tag of 255", 0);
    SAME(2, 96, g2_hash(q->o, msg, 256, msg, 255), "g2_hash, tag of 255", 0);
    memcpy(kz, ks, sizeof kz);
    for (int i = 0; i < MAXN; i += 3) memset(kz + 32 * i, 0, 32);
    int ns[] = {0, 1, 2, 3, 7, 10, 31, 32, 33, 64, 100, 255, 256, 280, 780};
    for (size_t i = 0; i < sizeof ns / sizeof *ns; i++) {
      SAME(1, 48, g1_msm(q->o, q->p1, ks, ns[i]), "g1_msm", ns[i]);
      SAME(2, 96, g2_msm(q->o, q->p2, ks, ns[i]), "g2_msm", ns[i]);
      SAME(1, 48, g1_msm(q->o, q->p1, kz, ns[i]), "g1_msm with zero scalars", ns[i]);
      SAME(2, 96, g2_msm(q->o, q->p2, kz, ns[i]), "g2_msm with zero scalars", ns[i]);
    }
    /* repeated and opposite points and infinity, in a sum; zero and r - 1 as scalars */
    uint8_t zero[32] = {0}, last[32], inf1[48] = {0xc0}, inf2[96] = {0xc0};
    hex(last, "73eda753299d7d483339d80809a1d80553bda402fffe5bfeffffffff00000000");
#define EDGE(G, S, P)                                                                                        \
  do {                                                                                                       \
    size_t s = l->s##G;                                                                                      \
    uint8_t *sum = aligned_alloc(64, block(64 * s)), *sk = calloc(64, 32), *e = aligned_alloc(64, block(s)); \
    expect(l->g##G##_uncompress(e, inf##G) == 0, l, "infinity", G);                                          \
    l->g##G##_neg(u, l->P); l->g##G##_add(v, l->P, u); l->g##G##_compress(a, v);                              \
    expect(!memcmp(a, inf##G, S), l, "P + -P", G); expect(l->g##G##_equal(v, e) == 1, l, "0 = 0", G);          \
    l->g##G##_add(v, l->P, e); expect(l->g##G##_equal(v, l->P) == 1, l, "P + 0", G);                          \
    l->g##G##_add(v, e, l->P); expect(l->g##G##_equal(v, l->P) == 1, l, "0 + P", G);                          \
    expect(l->g##G##_equal(e, l->P) == 0 && l->g##G##_equal(l->P, e) == 0, l, "0 = P", G);                    \
    expect(l->g##G##_equal(u, l->P) == 0, l, "-P = P", G);                                                   \
    l->g##G##_mul(v, l->P, zero); expect(l->g##G##_equal(v, e) == 1, l, "0 P", G);                            \
    l->g##G##_mul(v, e, last); expect(l->g##G##_equal(v, e) == 1, l, "k 0", G);                               \
    l->g##G##_mul(v, l->P, last); expect(l->g##G##_equal(v, u) == 1, l, "(r-1) P = -P", G);                   \
    for (int i = 0; i < 64; i++) {                                                                           \
      memcpy(sum + i * s, i % 4 == 3 ? e : i % 2 ? u : l->P, s);                                             \
      memcpy(sk + 32 * i, i % 8 == 0 ? last : ks, 32);                                                       \
    }                                                                                                        \
    memcpy(w, e, s);                                                                                         \
    for (int i = 0; i < 64; i++) { l->g##G##_mul(v, sum + i * s, sk + 32 * i); l->g##G##_add(u, w, v); memcpy(w, u, s); } \
    for (int m = 1; m <= 64; m *= 8) {                                                                       \
      memcpy(w, e, s);                                                                                       \
      for (int i = 0; i < m; i++) { l->g##G##_mul(v, sum + i * s, sk + 32 * i); l->g##G##_add(u, w, v); memcpy(w, u, s); } \
      l->g##G##_msm(v, sum, sk, m); expect(l->g##G##_equal(v, w) == 1, l, "sum of edge points", m);           \
    }                                                                                                        \
  } while (0)
    EDGE(1, 48, p1);
    EDGE(2, 96, p2);
    /* encodings: each bit of a good one flipped, against the first library */
#define ENC(G, S)                                                                                            \
  for (int i = 0; i < POOL; i++) {                                                                           \
    expect(l->g##G##_uncompress(l->o, r->c##G[i]) == 0, l, "uncompress", i);                                 \
    l->g##G##_compress(a, l->o); expect(!memcmp(a, r->c##G[i], S), l, "uncompress, compress", i);             \
    for (int bit = 0; bit < 8 * S; bit++) {                                                                  \
      memcpy(in, r->c##G[i], S); in[bit / 8] ^= 1 << (bit % 8);                                              \
      int x = l->g##G##_uncompress(l->o, in), y = r->g##G##_uncompress(r->o, in);                            \
      expect(x == y, l, "uncompress of a changed encoding: another code", bit);                              \
    }                                                                                                        \
  }
    ENC(1, 48)
    ENC(2, 96)
    /* e(aP, Q) = e(P, aQ), and not e(P, Q); products; infinity gives one */
    for (int i = 0; i < POOL; i++) {
      uint8_t *m1 = aligned_alloc(64, 4096), *m2 = aligned_alloc(64, 4096), *m3 = aligned_alloc(64, 4096);
      l->g1_mul(u, l->p1 + i * l->s1, ks + 32 * i); l->miller(m1, u, l->p2);
      l->g2_mul(v, l->p2, ks + 32 * i); l->miller(m2, l->p1 + i * l->s1, v);
      l->miller(m3, l->p1 + i * l->s1, l->p2);
      expect(l->final_verify(m1, m2) == 1, l, "bilinear", i);
      expect(l->final_verify(m1, m3) == 0, l, "unequal pairings", i);
      l->g1_neg(w, u); l->miller(m3, w, l->p2); l->ml_mul(w, m1, m3);
      l->g1_uncompress(u, inf1); l->miller(m2, u, l->p2);
      expect(l->final_verify(w, m2) == 1, l, "e(P,Q) e(-P,Q) = 1", i);
      l->g2_uncompress(v, inf2); l->miller(m3, l->p1, v);
      expect(l->final_verify(m3, m2) == 1, l, "infinity of G2", i);
      free(m1); free(m2); free(m3);
    }
    printf("checked %s\n", l->name);
  }
  printf("%d failures\n", failures);
  exit(failures != 0);
}

int main(int argc, char **argv) {
  static Lib ls[LIBS];
  int benching = argc > 3 && !strcmp(argv[1], "bench"), from = benching ? 3 : 2;
  if (argc <= from || argc - from > LIBS || (!benching && strcmp(argv[1], "check"))) die("usage: see drive.c", argv[0]);
  for (int i = 0; i < MAXN * 32; i += 8) { uint64_t x = next(); memcpy(ks + i, &x, 8); }
  for (int i = 0; i < MAXN; i++) ks[32 * i] &= 0x3f; /* below the group order */
  for (size_t i = 0; i < sizeof msg; i++) msg[i] = next();
  for (int i = from; i < argc; i++) load(&ls[i - from], argv[i]);
  if (benching) bench(ls, argc - from, atof(argv[2])); else check(ls, argc - from);
}
