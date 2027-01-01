/* SPDX-License-Identifier: Apache-2.0 */
#include <stdlib.h>
#include <string.h>
#include "blst.h"
#include "scarab_bls.h"

int sb_init(void) { return SB_OK; }
const char *sb_name(void) { return "blst v0.3.17, portable, run-time choice of ADX"; }
void sb_sizes(size_t o[3]) { o[0] = sizeof(blst_p1); o[1] = sizeof(blst_p2); o[2] = sizeof(blst_fp12); }

static int code(BLST_ERROR e) {
  switch (e) {
  case BLST_SUCCESS: return SB_OK;
  case BLST_BAD_ENCODING: return SB_BAD_ENCODING;
  case BLST_POINT_NOT_ON_CURVE: return SB_NOT_ON_CURVE;
  case BLST_POINT_NOT_IN_GROUP: return SB_NOT_IN_GROUP;
  default: return SB_FAULT;
  }
}

/* As cardano-crypto-class and Plutus drive blst. Below 32 points blst's own callers multiply one by one; here the
 * library's routine gets every n, as blsMSM of cardano-base does. */
#define GROUP(G, P, SIZE)                                                                                    \
  int sb_g##G##_uncompress(void *out, const uint8_t in[SIZE]) {                                              \
    blst_##P##_affine a;                                                                                     \
    int e = code(blst_##P##_uncompress(&a, in));                                                             \
    if (e) return e;                                                                                         \
    if (!blst_##P##_affine_in_g##G(&a)) return SB_NOT_IN_GROUP;                                              \
    blst_##P##_from_affine(out, &a);                                                                         \
    return SB_OK;                                                                                            \
  }                                                                                                          \
  int sb_g##G##_compress(uint8_t out[SIZE], const void *p) { blst_##P##_compress(out, p); return SB_OK; }    \
  int sb_g##G##_add(void *out, const void *a, const void *b) {                                               \
    blst_##P##_add_or_double(out, a, b);                                                                     \
    return SB_OK;                                                                                            \
  }                                                                                                          \
  int sb_g##G##_neg(void *out, const void *a) {                                                              \
    memcpy(out, a, sizeof(blst_##P));                                                                        \
    blst_##P##_cneg(out, 1);                                                                                 \
    return SB_OK;                                                                                            \
  }                                                                                                          \
  int sb_g##G##_equal(const void *a, const void *b) { return blst_##P##_is_equal(a, b); }                    \
  int sb_g##G##_mul(void *out, const void *p, const uint8_t k[32]) {                                         \
    uint8_t le[32];                                                                                          \
    for (int i = 0; i < 32; i++) le[i] = k[31 - i];                                                          \
    blst_##P##_mult(out, p, le, 256);                                                                        \
    return SB_OK;                                                                                            \
  }                                                                                                          \
  int sb_g##G##_msm(void *out, const void *ps, const uint8_t *ks, size_t n) {                                \
    const blst_##P *points = ps;                                                                             \
    memset(out, 0, sizeof(blst_##P));                                                                        \
    if (n == 0) return SB_OK;                                                                                \
    blst_##P *kept = malloc(n * sizeof *kept);                                                               \
    blst_##P##_affine *affine = malloc(n * sizeof *affine);                                                  \
    uint8_t *le = malloc(32 * n);                                                                            \
    limb_t *scratch = malloc(blst_##P##s_mult_pippenger_scratch_sizeof(n));                                  \
    int ok = kept && affine && le && scratch;                                                                \
    size_t m = 0;                                                                                            \
    for (size_t i = 0; ok && i < n; i++) /* the batch conversion takes no infinity */                        \
      if (!blst_##P##_is_inf(&points[i])) {                                                                  \
        kept[m] = points[i];                                                                                 \
        for (int j = 0; j < 32; j++) le[32 * m + j] = ks[32 * i + 31 - j];                                   \
        m++;                                                                                                 \
      }                                                                                                      \
    if (ok && m > 0) {                                                                                       \
      const blst_##P *from[2] = {kept, NULL};                                                                \
      const blst_##P##_affine *of[2] = {affine, NULL};                                                       \
      const byte *by[2] = {le, NULL};                                                                        \
      blst_##P##s_to_affine(affine, from, m);                                                                \
      blst_##P##s_mult_pippenger(out, of, m, by, 255, scratch);                                              \
    }                                                                                                        \
    free(kept); free(affine); free(le); free(scratch);                                                       \
    return ok ? SB_OK : SB_FAULT;                                                                            \
  }                                                                                                          \
  int sb_g##G##_hash(void *out, const uint8_t *m, size_t ml, const uint8_t *d, size_t dl) {                  \
    blst_hash_to_g##G(out, m, ml, d, dl, NULL, 0);                                                           \
    return SB_OK;                                                                                            \
  }
GROUP(1, p1, 48)
GROUP(2, p2, 96)

int sb_miller(void *out, const void *p1, const void *p2) {
  blst_p1_affine a;
  blst_p2_affine b;
  blst_p1_to_affine(&a, p1);
  blst_p2_to_affine(&b, p2);
  blst_miller_loop(out, &b, &a);
  return SB_OK;
}
int sb_ml_mul(void *out, const void *a, const void *b) { blst_fp12_mul(out, a, b); return SB_OK; }
int sb_final_verify(const void *a, const void *b) { return blst_fp12_finalverify(a, b); }
