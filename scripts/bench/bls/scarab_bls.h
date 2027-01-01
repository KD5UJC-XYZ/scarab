/* SPDX-License-Identifier: Apache-2.0
 *
 * The one C interface behind which every BLS12-381 library is measured and replayed (#2056, stage 2).
 *
 * A value is a caller-owned block of sb_sizes() bytes, 16-byte aligned, that holds no pointer, so it can be
 * copied with memcpy. No function keeps a pointer, allocates what the caller must free, starts a thread or
 * writes to an input; an output may not alias an input. Points are group elements in the library's own
 * coordinates, never an encoding. Every function can be called from any thread.
 */
#ifndef SCARAB_BLS_H
#define SCARAB_BLS_H
#include <stddef.h>
#include <stdint.h>

#define SB_OK 0
#define SB_BAD_ENCODING 1  /* flags, x >= p, or an infinity that is not c0 00..00 */
#define SB_NOT_ON_CURVE 2
#define SB_NOT_IN_GROUP 3
#define SB_FAULT (-1)      /* the library failed in a way none of the above names */

/* One-time set-up, called once before anything else. */
int sb_init(void);
/* "<library> <version>", then how it was built and which CPU code it chose. Static storage. */
const char *sb_name(void);
/* The sizes of a G1 point, a G2 point and a Miller loop's result. */
void sb_sizes(size_t out[3]);

/* Compressed points as blst reads them (Zcash format: 48 and 96 bytes, x.c1 first). Errors in this order:
 * encoding, curve, group. */
int sb_g1_uncompress(void *out, const uint8_t in[48]);
int sb_g2_uncompress(void *out, const uint8_t in[96]);
int sb_g1_compress(uint8_t out[48], const void *p);
int sb_g2_compress(uint8_t out[96], const void *p);

/* Complete: any operands, equal ones, opposite ones and infinity included. */
int sb_g1_add(void *out, const void *a, const void *b);
int sb_g2_add(void *out, const void *a, const void *b);
int sb_g1_neg(void *out, const void *a);
int sb_g2_neg(void *out, const void *a);
/* 1 equal, 0 not, SB_FAULT. */
int sb_g1_equal(const void *a, const void *b);
int sb_g2_equal(const void *a, const void *b);

/* k: 32 bytes, big-endian, already reduced below the group order; 0 is allowed. */
int sb_g1_mul(void *out, const void *p, const uint8_t k[32]);
int sb_g2_mul(void *out, const void *p, const uint8_t k[32]);
/* The sum of ks[i] * ps[i]; ps: n points one after another, ks: n scalars of 32 bytes. n may be 0. The library's
 * own multi-scalar routine, on the calling thread alone. Points and scalars may be zero or repeated. */
int sb_g1_msm(void *out, const void *ps, const uint8_t *ks, size_t n);
int sb_g2_msm(void *out, const void *ps, const uint8_t *ks, size_t n);

/* RFC 9380, BLS12381G1_XMD:SHA-256_SSWU_RO_ and BLS12381G2_XMD:SHA-256_SSWU_RO_; dst: 0 to 255 bytes, any. */
int sb_g1_hash(void *out, const uint8_t *msg, size_t msg_len, const uint8_t *dst, size_t dst_len);
int sb_g2_hash(void *out, const uint8_t *msg, size_t msg_len, const uint8_t *dst, size_t dst_len);

/* A Miller loop without the final exponentiation; an infinity on either side gives one. */
int sb_miller(void *out, const void *p1, const void *p2);
int sb_ml_mul(void *out, const void *a, const void *b);
/* 1 if a and b are equal after the final exponentiation, 0 if not, SB_FAULT. */
int sb_final_verify(const void *a, const void *b);
#endif
