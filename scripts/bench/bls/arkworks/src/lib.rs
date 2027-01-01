// SPDX-License-Identifier: Apache-2.0
//! arkworks behind scarab_bls.h.
use ark_bls12_381::{g1, g2, Bls12_381, Fq, Fq12, Fr};
use ark_ec::hashing::curve_maps::wb::{WBConfig, WBMap};
use ark_ec::hashing::{map_to_curve_hasher::MapToCurveBasedHasher, HashToCurve};
use ark_ec::pairing::{MillerLoopOutput, Pairing};
use ark_ec::scalar_mul::{glv::GLVConfig, variable_base::VariableBaseMSM};
use ark_ec::short_weierstrass::{Affine, Projective};
use ark_ec::CurveGroup;
use ark_ff::{field_hashers::DefaultFieldHasher, BigInt, One, PrimeField};
use ark_serialize::{CanonicalDeserialize, CanonicalSerialize, Compress, Validate};
use core::ffi::{c_char, c_int, c_void};
use core::slice::from_raw_parts;
use std::panic::{catch_unwind, AssertUnwindSafe};

const OK: c_int = 0;
const BAD_ENCODING: c_int = 1;
const NOT_ON_CURVE: c_int = 2;
const NOT_IN_GROUP: c_int = 3;
const FAULT: c_int = -1;

#[cfg(all(feature = "asm", target_feature = "adx", target_feature = "bmi2"))]
const NAME: &core::ffi::CStr = c"arkworks 0.6.0, native: built for ADX and BMI2, asm feature, no run-time choice";
#[cfg(not(all(feature = "asm", target_feature = "adx", target_feature = "bmi2")))]
const NAME: &core::ffi::CStr = c"arkworks 0.6.0, portable: x86-64 baseline, no assembly, no run-time choice";

fn guard(f: impl FnOnce() -> Option<c_int>) -> c_int {
    catch_unwind(AssertUnwindSafe(f)).ok().flatten().unwrap_or(FAULT)
}

unsafe fn put<T>(out: *mut c_void, value: T) -> Option<c_int> {
    out.cast::<T>().write(value);
    Some(OK)
}

/// A scalar or coordinate of N limbs from its big-endian bytes.
fn limbs<const N: usize>(be: &[u8]) -> BigInt<N> {
    let mut r = BigInt::<N>([0; N]);
    for (limb, bytes) in r.0.iter_mut().zip(be.rchunks_exact(8)) {
        *limb = u64::from_be_bytes(bytes.try_into().unwrap());
    }
    r
}

/// arkworks has one error for every refusal. Called on a refused encoding: was it good up to the curve equation?
fn well_formed(input: &[u8]) -> bool {
    let mut x = [0u8; 96];
    x[..input.len()].copy_from_slice(input);
    x[0] &= 0x1f;
    input[0] >> 6 == 0b10 && x[..input.len()].chunks_exact(48).all(|c| Fq::from_bigint(limbs(c)).is_some())
}

fn uncompress<P: GLVConfig>(input: &[u8]) -> Result<Projective<P>, c_int> {
    match Affine::<P>::deserialize_with_mode(input, Compress::Yes, Validate::No) {
        Ok(a) if a.is_in_correct_subgroup_assuming_on_curve() => Ok(a.into()),
        Ok(_) => Err(NOT_IN_GROUP),
        Err(_) if well_formed(input) => Err(NOT_ON_CURVE),
        Err(_) => Err(BAD_ENCODING),
    }
}

fn hash<P: GLVConfig + WBConfig>(msg: &[u8], dst: &[u8]) -> Option<Projective<P>>
where
    WBMap<P>: ark_ec::hashing::map_to_curve_hasher::MapToCurve<Projective<P>>,
    DefaultFieldHasher<sha2::Sha256>: ark_ff::field_hashers::HashToField<P::BaseField>,
{
    let h = MapToCurveBasedHasher::<Projective<P>, DefaultFieldHasher<sha2::Sha256>, WBMap<P>>::new(dst).ok()?;
    h.hash(msg).ok().map(Into::into)
}

/// A C caller may pass a null pointer with a length of 0; a slice may not hold one.
unsafe fn bytes<'a>(p: *const u8, n: usize) -> &'a [u8] {
    if n == 0 { &[] } else { from_raw_parts(p, n) }
}

macro_rules! group {
    ($cfg:ty, $size:literal, $uncompress:ident, $compress:ident, $add:ident, $neg:ident, $equal:ident, $mul:ident,
     $msm:ident, $hash:ident) => {
        #[no_mangle]
        pub unsafe extern "C" fn $uncompress(out: *mut c_void, input: *const u8) -> c_int {
            guard(|| match uncompress::<$cfg>(from_raw_parts(input, $size)) {
                Ok(p) => put(out, p),
                Err(e) => Some(e),
            })
        }
        #[no_mangle]
        pub unsafe extern "C" fn $compress(out: *mut u8, p: *const c_void) -> c_int {
            guard(|| {
                let mut b = [0u8; $size];
                (*p.cast::<Projective<$cfg>>()).into_affine().serialize_compressed(&mut b[..]).ok()?;
                put(out.cast(), b)
            })
        }
        #[no_mangle]
        pub unsafe extern "C" fn $add(out: *mut c_void, a: *const c_void, b: *const c_void) -> c_int {
            guard(|| put(out, *a.cast::<Projective<$cfg>>() + *b.cast::<Projective<$cfg>>()))
        }
        #[no_mangle]
        pub unsafe extern "C" fn $neg(out: *mut c_void, a: *const c_void) -> c_int {
            guard(|| put(out, -*a.cast::<Projective<$cfg>>()))
        }
        #[no_mangle]
        pub unsafe extern "C" fn $equal(a: *const c_void, b: *const c_void) -> c_int {
            guard(|| Some((*a.cast::<Projective<$cfg>>() == *b.cast::<Projective<$cfg>>()) as c_int))
        }
        /// The library's GLV routine, called by name: its operator `*` uses it for G1 only.
        #[no_mangle]
        pub unsafe extern "C" fn $mul(out: *mut c_void, p: *const c_void, k: *const u8) -> c_int {
            guard(|| {
                let k = Fr::from_bigint(limbs(from_raw_parts(k, 32)))?;
                put(out, <$cfg>::glv_mul_projective(*p.cast::<Projective<$cfg>>(), k))
            })
        }
        #[no_mangle]
        pub unsafe extern "C" fn $msm(out: *mut c_void, ps: *const c_void, ks: *const u8, n: usize) -> c_int {
            guard(|| {
                if n == 0 {
                    return put(out, Projective::<$cfg>::default());
                }
                let points = Projective::<$cfg>::normalize_batch(from_raw_parts(ps.cast(), n));
                let scalars: Vec<BigInt<4>> = bytes(ks, 32 * n).chunks_exact(32).map(limbs).collect();
                put(out, <Projective<$cfg> as VariableBaseMSM>::msm_bigint(&points, &scalars))
            })
        }
        #[no_mangle]
        pub unsafe extern "C" fn $hash(
            out: *mut c_void, msg: *const u8, msg_len: usize, dst: *const u8, dst_len: usize,
        ) -> c_int {
            guard(|| put(out, hash::<$cfg>(bytes(msg, msg_len), bytes(dst, dst_len))?))
        }
    };
}
group!(g1::Config, 48, sb_g1_uncompress, sb_g1_compress, sb_g1_add, sb_g1_neg, sb_g1_equal, sb_g1_mul, sb_g1_msm,
    sb_g1_hash);
group!(g2::Config, 96, sb_g2_uncompress, sb_g2_compress, sb_g2_add, sb_g2_neg, sb_g2_equal, sb_g2_mul, sb_g2_msm,
    sb_g2_hash);

#[no_mangle]
pub extern "C" fn sb_init() -> c_int {
    OK
}
#[no_mangle]
pub extern "C" fn sb_name() -> *const c_char {
    NAME.as_ptr()
}
#[no_mangle]
pub unsafe extern "C" fn sb_sizes(out: *mut usize) {
    let sizes = [size_of::<Projective<g1::Config>>(), size_of::<Projective<g2::Config>>(), size_of::<Fq12>()];
    out.cast::<[usize; 3]>().write(sizes);
}

#[no_mangle]
pub unsafe extern "C" fn sb_miller(out: *mut c_void, p1: *const c_void, p2: *const c_void) -> c_int {
    guard(|| {
        let p = (*p1.cast::<Projective<g1::Config>>()).into_affine();
        let q = (*p2.cast::<Projective<g2::Config>>()).into_affine();
        put(out, Bls12_381::multi_miller_loop([p], [q]).0)
    })
}
#[no_mangle]
pub unsafe extern "C" fn sb_ml_mul(out: *mut c_void, a: *const c_void, b: *const c_void) -> c_int {
    guard(|| put(out, *a.cast::<Fq12>() * *b.cast::<Fq12>()))
}
/// One final exponentiation for two values, as blst does it: that of a times the conjugate of b, which the
/// exponentiation sends to the inverse of b's.
#[no_mangle]
pub unsafe extern "C" fn sb_final_verify(a: *const c_void, b: *const c_void) -> c_int {
    guard(|| {
        let mut f = *b.cast::<Fq12>();
        f.conjugate_in_place();
        f *= &*a.cast::<Fq12>();
        let e = Bls12_381::final_exponentiation(MillerLoopOutput(f))?;
        Some(e.0.is_one() as c_int)
    })
}
