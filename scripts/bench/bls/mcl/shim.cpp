/* SPDX-License-Identifier: Apache-2.0 */
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <mcl/bls12_381.hpp>
#include <mcl/bint.hpp>
#include <mcl/bn_c384_256.h>
extern "C" {
#include "scarab_bls.h"
}

#pragma GCC visibility push(default)
extern "C" {

static char name[160];

/* All of this is state of the process, set once: the curve, the encoding, and no group check while decoding, so that
 * sb_g*_uncompress can tell a point outside the group from the other errors. */
int sb_init(void) {
  if (mclBn_init(MCL_BLS12_381, MCLBN_COMPILED_TIME_VAR)) return SB_FAULT;
  mclBn_setETHserialization(1);
  mclBn_verifyOrderG1(0);
  mclBn_verifyOrderG2(0);
  const uint32_t cpu = mcl::bint::getCpuType();
  const int adx = (cpu & mcl::bint::tAVX_BMI2_ADX) != 0;
#ifdef MCL_STATIC_CODE
  const char *field = adx ? "static ADX code" : "portable code";
#else
  const char *field = mcl::Fp::getOp().fg && adx ? "JIT ADX code" : "portable code";
#endif
  const char *msm = cpu & mcl::bint::tAVX512_IFMA ? "AVX-512 IFMA" : cpu & mcl::bint::tAVX_IFMA ? "AVX-IFMA" : "no IFMA";
  const int v = mclBn_getVersion();
  snprintf(name, sizeof name, "mcl v%x.%02x, run-time choice: field %s, sums %s", v >> 12, v >> 4 & 0xff, field, msm);
  return SB_OK;
}
const char *sb_name(void) { return name; }
void sb_sizes(size_t o[3]) { o[0] = sizeof(mclBnG1); o[1] = sizeof(mclBnG2); o[2] = sizeof(mclBnGT); }

/* mcl refuses with one code. What it refused is read from the input again: the flags, then each coordinate below p. */
static int refused(const uint8_t *in, size_t size) {
  uint8_t x[48];
  if ((in[0] & 0xc0) != 0x80) return SB_BAD_ENCODING; /* not compressed, or an infinity that is not c0 00..00 */
  for (size_t i = 0; i < size; i += 48) {
    mclBnFp f;
    memcpy(x, in + i, 48);
    if (i == 0) x[0] &= 0x1f;
    if (mclBnFp_deserialize(&f, x, 48) != 48) return SB_BAD_ENCODING;
  }
  return SB_NOT_ON_CURVE;
}

#define GROUP(G, SIZE)                                                                                       \
  int sb_g##G##_uncompress(void *out, const uint8_t in[SIZE]) {                                              \
    mclBnG##G p;                                                                                             \
    if (mclBnG##G##_deserialize(&p, in, SIZE) != SIZE) return refused(in, SIZE);                             \
    if (!mclBnG##G##_isValidOrder(&p)) return SB_NOT_IN_GROUP;                                               \
    memcpy(out, &p, sizeof p);                                                                               \
    return SB_OK;                                                                                            \
  }                                                                                                          \
  int sb_g##G##_compress(uint8_t out[SIZE], const void *p) {                                                 \
    return mclBnG##G##_serialize(out, SIZE, (const mclBnG##G *)p) == SIZE ? SB_OK : SB_FAULT;                \
  }                                                                                                          \
  int sb_g##G##_add(void *out, const void *a, const void *b) {                                               \
    mclBnG##G##_add((mclBnG##G *)out, (const mclBnG##G *)a, (const mclBnG##G *)b);                           \
    return SB_OK;                                                                                            \
  }                                                                                                          \
  int sb_g##G##_neg(void *out, const void *a) {                                                              \
    mclBnG##G##_neg((mclBnG##G *)out, (const mclBnG##G *)a);                                                 \
    return SB_OK;                                                                                            \
  }                                                                                                          \
  int sb_g##G##_equal(const void *a, const void *b) {                                                        \
    return mclBnG##G##_isEqual((const mclBnG##G *)a, (const mclBnG##G *)b);                                  \
  }                                                                                                          \
  int sb_g##G##_mul(void *out, const void *p, const uint8_t k[32]) {                                         \
    mclBnFr s;                                                                                               \
    if (mclBnFr_deserialize(&s, k, 32) != 32) return SB_FAULT;                                               \
    mclBnG##G##_mul((mclBnG##G *)out, (const mclBnG##G *)p, &s);                                             \
    return SB_OK;                                                                                            \
  }                                                                                                          \
  int sb_g##G##_msm(void *out, const void *ps, const uint8_t *ks, size_t n) {                                \
    mclBnFr *s = (mclBnFr *)malloc((n ? n : 1) * sizeof *s);                                                 \
    int ok = s != NULL;                                                                                      \
    for (size_t i = 0; ok && i < n; i++) ok = mclBnFr_deserialize(&s[i], ks + 32 * i, 32) == 32;             \
    if (ok) mclBnG##G##_mulVec((mclBnG##G *)out, (const mclBnG##G *)ps, s, n);                               \
    free(s);                                                                                                 \
    return ok ? SB_OK : SB_FAULT;                                                                            \
  }                                                                                                          \
  int sb_g##G##_hash(void *out, const uint8_t *m, size_t ml, const uint8_t *d, size_t dl) {                  \
    return mclBnG##G##_hashAndMapToWithDst((mclBnG##G *)out, m, ml, (const char *)d, dl) ? SB_FAULT : SB_OK; \
  }
GROUP(1, 48)
GROUP(2, 96)

int sb_miller(void *out, const void *p1, const void *p2) {
  mclBn_millerLoop((mclBnGT *)out, (const mclBnG1 *)p1, (const mclBnG2 *)p2);
  return SB_OK;
}
int sb_ml_mul(void *out, const void *a, const void *b) {
  mclBnGT_mul((mclBnGT *)out, (const mclBnGT *)a, (const mclBnGT *)b);
  return SB_OK;
}
/* mclBnGT_inv is the conjugate, which the final exponentiation turns into the inverse: one exponentiation, not two. */
int sb_final_verify(const void *a, const void *b) {
  mclBnGT t;
  mclBnGT_inv(&t, (const mclBnGT *)b);
  mclBnGT_mul(&t, &t, (const mclBnGT *)a);
  mclBn_finalExp(&t, &t);
  return mclBnGT_isOne(&t);
}
}
#pragma GCC visibility pop
