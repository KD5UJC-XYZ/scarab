# SPDX-License-Identifier: Apache-2.0
#
# Written in Nim because the C API of Constantine v0.2.0 has no pairing, only the protocols built on one. The
# low-level modules imported here are documented as having no stability guarantee.

import
  constantine/platforms/abstractions,
  constantine/named/algebras,
  constantine/math/[arithmetic, ec_shortweierstrass, extension_fields],
  constantine/math/io/io_bigints,
  constantine/hashes,
  constantine/serialization/[codecs_status_codes, codecs_bls12_381],
  constantine/lowlevel_elliptic_curves,
  constantine/lowlevel_pairing_curves
when defined(amd64):
  import constantine/platforms/isa_x86/cpudetect_x86

{.push raises: [], checks: off.}

const
  SB_OK = cint 0
  SB_BAD_ENCODING = cint 1
  SB_NOT_ON_CURVE = cint 2
  SB_NOT_IN_GROUP = cint 3
  SB_FAULT = cint(-1)
  Batch = 256 # batchAffine keeps a word a point on the stack

type
  A1 = EC_ShortW_Aff[Fp[BLS12_381], G1]
  A2 = EC_ShortW_Aff[Fp2[BLS12_381], G2]
  P1 = EC_ShortW_Jac[Fp[BLS12_381], G1]
  P2 = EC_ShortW_Jac[Fp2[BLS12_381], G2]
  Gt = Fp12[BLS12_381]
  Scalar = Fr[BLS12_381].getBigInt()
  Bytes = ptr UncheckedArray[byte]

static: doAssert alignof(P1) <= 16 and alignof(P2) <= 16 and alignof(Gt) <= 16

{.pragma: api, exportc, dynlib, noconv.}

proc malloc(n: csize_t): pointer {.importc, header: "<stdlib.h>".}
proc free(p: pointer) {.importc, header: "<stdlib.h>".}

proc sb_init(): cint {.api.} = SB_OK # the CPU is examined when the library is loaded; no NimMain is needed

proc sb_name(): cstring {.api.} =
  when defined(amd64):
    if hasAdx(): cstring"constantine v0.2.0, portable, run-time choice of ADX: yes"
    else: cstring"constantine v0.2.0, portable, run-time choice of ADX: no"
  else: cstring"constantine v0.2.0"

proc sb_sizes(o: ptr array[3, csize_t]) {.api.} =
  o[] = [csize_t sizeof(P1), csize_t sizeof(P2), csize_t sizeof(Gt)]

func code(s: CttCodecEccStatus): cint =
  case s
  of cttCodecEcc_Success, cttCodecEcc_PointAtInfinity: SB_OK
  of cttCodecEcc_InvalidEncoding, cttCodecEcc_CoordinateGreaterThanOrEqualModulus: SB_BAD_ENCODING
  of cttCodecEcc_PointNotOnCurve: SB_NOT_ON_CURVE
  of cttCodecEcc_PointNotInSubgroup: SB_NOT_IN_GROUP

func scalar(k: Bytes): Scalar {.noInit.} =
  discard result.unmarshal(k.toOpenArray(0, 31), bigEndian)

proc msm[P, A](r: var P, ps: ptr UncheckedArray[P], ks: Bytes, n: int, _: typedesc[A]): cint =
  r.setNeutral()
  if n == 0: return SB_OK
  let affs = cast[ptr UncheckedArray[A]](malloc(csize_t(n * sizeof(A))))
  let coefs = cast[ptr UncheckedArray[Scalar]](malloc(csize_t(n * sizeof(Scalar))))
  result = SB_FAULT
  if affs != nil and coefs != nil:
    for i in countup(0, n - 1, Batch):
      batchAffine(cast[ptr UncheckedArray[A]](affs[i].addr), cast[ptr UncheckedArray[P]](ps[i].addr), min(Batch, n - i))
    for i in 0 ..< n: coefs[i] = scalar(cast[Bytes](ks[32 * i].addr))
    r.multiScalarMul_vartime(coefs, affs, n)
    result = SB_OK
  free(affs)
  free(coefs)

template group(G, P, A: untyped, size: static int, deserialize, serialize: untyped) =
  proc `sb _ G _ uncompress`(o: ptr P, i: ptr array[size, byte]): cint {.api.} =
    var a {.noInit.}: A
    result = code(a.deserialize(i[]))
    if result == SB_OK: o[].fromAffine(a)
  proc `sb _ G _ compress`(o: ptr array[size, byte], p: ptr P): cint {.api.} =
    var a {.noInit.}: A
    a.affine(p[])
    code(o[].serialize(a))
  proc `sb _ G _ add`(o, a, b: ptr P): cint {.api.} = (o[].sum_vartime(a[], b[]); SB_OK)
  proc `sb _ G _ neg`(o, a: ptr P): cint {.api.} = (o[].neg(a[]); SB_OK)
  proc `sb _ G _ equal`(a, b: ptr P): cint {.api.} = cint(bool(a[] == b[]))
  proc `sb _ G _ mul`(o, p: ptr P, k: Bytes): cint {.api.} =
    o[] = p[]
    o[].scalarMul_vartime(scalar(k))
    SB_OK
  proc `sb _ G _ msm`(o: ptr P, ps: ptr UncheckedArray[P], ks: Bytes, n: csize_t): cint {.api.} =
    o[].msm(ps, ks, int n, A)
  proc `sb _ G _ hash`(o: ptr P, m: Bytes, ml: csize_t, d: Bytes, dl: csize_t): cint {.api.} =
    sha256.hashToCurve(128, o[], [], m.toOpenArray(0, int(ml) - 1), d.toOpenArray(0, int(dl) - 1))
    SB_OK

group(g1, P1, A1, 48, deserialize_g1_compressed, serialize_g1_compressed)
group(g2, P2, A2, 96, deserialize_g2_compressed, serialize_g2_compressed)

proc sb_miller(o: ptr Gt, p: ptr P1, q: ptr P2): cint {.api.} =
  if bool(p[].isNeutral() or q[].isNeutral()): # the library's loop takes no infinity
    o[].setOne()
    return SB_OK
  var a {.noInit.}: A1
  var b {.noInit.}: A2
  a.affine(p[])
  b.affine(q[])
  o[].millerLoopAddchain(b, a)
  SB_OK

proc sb_ml_mul(o, a, b: ptr Gt): cint {.api.} = (o[].prod(a[], b[]); SB_OK)

proc sb_final_verify(a, b: ptr Gt): cint {.api.} =
  # conj(a) is 1/a after the final exponentiation, so one exponentiation is enough
  var t {.noInit.}: Gt
  t.conj(a[])
  t *= b[]
  t.finalExp()
  cint(bool(t.isOne()))
