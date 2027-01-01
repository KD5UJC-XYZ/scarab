// SPDX-License-Identifier: Apache-2.0

package main

/*
#include "scarab_bls.h"
typedef const uint8_t cu8;
typedef const void cvoid;
typedef const char cchar;
*/
import "C"

import (
	"math/big"
	"unsafe"

	"github.com/consensys/gnark-crypto/ecc"
	bls "github.com/consensys/gnark-crypto/ecc/bls12-381"
	"github.com/consensys/gnark-crypto/ecc/bls12-381/fp"
	"github.com/consensys/gnark-crypto/ecc/bls12-381/fr"
	"github.com/consensys/gnark-crypto/utils/cpu"
)

// With scarab_bls.h included above, the C compiler checks every signature below against it.

var name *C.cchar

func main() {}

//export sb_init
func sb_init() C.int {
	how := "gnark-crypto v0.23.0, go1.27.5, GOAMD64=v1, run-time choice of ADX: "
	if cpu.SupportADX {
		name = (*C.cchar)(C.CString(how + "on"))
	} else {
		name = (*C.cchar)(C.CString(how + "off"))
	}
	return C.SB_OK
}

//export sb_name
func sb_name() *C.cchar { return name }

//export sb_sizes
func sb_sizes(out *C.size_t) {
	o := unsafe.Slice(out, 3)
	o[0] = C.size_t(unsafe.Sizeof(bls.G1Jac{}))
	o[1] = C.size_t(unsafe.Sizeof(bls.G2Jac{}))
	o[2] = C.size_t(unsafe.Sizeof(bls.GT{}))
}

// A panic on the calling goroutine becomes SB_FAULT. One in a goroutine that the library starts (the sums), and
// every fatal error of the Go runtime, still ends the process.
func fault(r *C.int) {
	if recover() != nil {
		*r = C.SB_FAULT
	}
}

func truth(b bool) C.int {
	if b {
		return 1
	}
	return 0
}

func bytes(p *C.cu8, n C.size_t) []byte {
	if n == 0 {
		return nil
	}
	return unsafe.Slice((*byte)(unsafe.Pointer(p)), n)
}

func scalar(k *C.cu8) *big.Int { return new(big.Int).SetBytes(bytes(k, 32)) }

func scalars(ks *C.cu8, n C.size_t) []fr.Element {
	s := make([]fr.Element, n)
	for i, b := 0, bytes(ks, 32*n); i < len(s); i++ {
		s[i].SetBytes(b[32*i : 32*i+32])
	}
	return s
}

func g1(p *C.cvoid) *bls.G1Jac { return (*bls.G1Jac)(unsafe.Pointer(p)) }
func g2(p *C.cvoid) *bls.G2Jac { return (*bls.G2Jac)(unsafe.Pointer(p)) }
func gt(p *C.cvoid) *bls.GT    { return (*bls.GT)(unsafe.Pointer(p)) }

// To affine; FromJacobian inverts even when Z is one.
func affine1(p *bls.G1Jac) (a bls.G1Affine) {
	if p.Z.IsOne() {
		a.X, a.Y = p.X, p.Y
	} else {
		a.FromJacobian(p)
	}
	return
}
func affine2(p *bls.G2Jac) (a bls.G2Affine) {
	if p.Z.IsOne() {
		a.X, a.Y = p.X, p.Y
	} else {
		a.FromJacobian(p)
	}
	return
}

// SetBytes names some failures and not others, so a refused encoding is looked at again. It leaves Y at zero
// when there is no square root, and the whole point in place when only the group check failed.
func canonical(x []byte) bool {
	var e fp.Element
	return e.SetBytesCanonical(x) == nil
}
func refused(in []byte, infinity, onCurve bool) C.int {
	head := append([]byte{in[0] & 0x1f}, in[1:48]...)
	flags := in[0] >> 5
	switch {
	case flags != 4 && flags != 5, !canonical(head), len(in) == 96 && !canonical(in[48:]):
		return C.SB_BAD_ENCODING
	case infinity || !onCurve:
		return C.SB_NOT_ON_CURVE
	default:
		return C.SB_NOT_IN_GROUP
	}
}

//export sb_g1_uncompress
func sb_g1_uncompress(out unsafe.Pointer, in *C.cu8) (r C.int) {
	defer fault(&r)
	var a bls.G1Affine
	b := bytes(in, 48)
	if _, err := a.SetBytes(b); err != nil {
		return refused(b, a.IsInfinity(), a.IsOnCurve())
	}
	g1((*C.cvoid)(out)).FromAffine(&a)
	return C.SB_OK
}

//export sb_g2_uncompress
func sb_g2_uncompress(out unsafe.Pointer, in *C.cu8) (r C.int) {
	defer fault(&r)
	var a bls.G2Affine
	b := bytes(in, 96)
	if _, err := a.SetBytes(b); err != nil {
		return refused(b, a.IsInfinity(), a.IsOnCurve())
	}
	g2((*C.cvoid)(out)).FromAffine(&a)
	return C.SB_OK
}

//export sb_g1_compress
func sb_g1_compress(out *C.uint8_t, p *C.cvoid) (r C.int) {
	defer fault(&r)
	a := affine1(g1(p))
	*(*[48]byte)(unsafe.Pointer(out)) = a.Bytes()
	return C.SB_OK
}

//export sb_g2_compress
func sb_g2_compress(out *C.uint8_t, p *C.cvoid) (r C.int) {
	defer fault(&r)
	a := affine2(g2(p))
	*(*[96]byte)(unsafe.Pointer(out)) = a.Bytes()
	return C.SB_OK
}

//export sb_g1_add
func sb_g1_add(out unsafe.Pointer, a, b *C.cvoid) (r C.int) {
	defer fault(&r)
	g1((*C.cvoid)(out)).Set(g1(a)).AddAssign(g1(b))
	return C.SB_OK
}

//export sb_g2_add
func sb_g2_add(out unsafe.Pointer, a, b *C.cvoid) (r C.int) {
	defer fault(&r)
	g2((*C.cvoid)(out)).Set(g2(a)).AddAssign(g2(b))
	return C.SB_OK
}

//export sb_g1_neg
func sb_g1_neg(out unsafe.Pointer, a *C.cvoid) (r C.int) {
	defer fault(&r)
	g1((*C.cvoid)(out)).Neg(g1(a))
	return C.SB_OK
}

//export sb_g2_neg
func sb_g2_neg(out unsafe.Pointer, a *C.cvoid) (r C.int) {
	defer fault(&r)
	g2((*C.cvoid)(out)).Neg(g2(a))
	return C.SB_OK
}

//export sb_g1_equal
func sb_g1_equal(a, b *C.cvoid) (r C.int) {
	defer fault(&r)
	return truth(g1(a).Equal(g1(b)))
}

//export sb_g2_equal
func sb_g2_equal(a, b *C.cvoid) (r C.int) {
	defer fault(&r)
	return truth(g2(a).Equal(g2(b)))
}

//export sb_g1_mul
func sb_g1_mul(out unsafe.Pointer, p *C.cvoid, k *C.cu8) (r C.int) {
	defer fault(&r)
	g1((*C.cvoid)(out)).ScalarMultiplication(g1(p), scalar(k))
	return C.SB_OK
}

//export sb_g2_mul
func sb_g2_mul(out unsafe.Pointer, p *C.cvoid, k *C.cu8) (r C.int) {
	defer fault(&r)
	g2((*C.cvoid)(out)).ScalarMultiplication(g2(p), scalar(k))
	return C.SB_OK
}

// NbTasks: 1 bounds the work in progress, not the threads: the library starts a goroutine per window.
var oneTask = ecc.MultiExpConfig{NbTasks: 1}

//export sb_g1_msm
func sb_g1_msm(out unsafe.Pointer, ps *C.cvoid, ks *C.cu8, n C.size_t) (r C.int) {
	defer fault(&r)
	sum := g1((*C.cvoid)(out))
	*sum = bls.G1Jac{}
	if n == 0 {
		return C.SB_OK
	}
	points := make([]bls.G1Affine, n)
	for i, p := range unsafe.Slice(g1(ps), n) {
		points[i] = affine1(&p)
	}
	if _, err := sum.MultiExp(points, scalars(ks, n), oneTask); err != nil {
		return C.SB_FAULT
	}
	return C.SB_OK
}

//export sb_g2_msm
func sb_g2_msm(out unsafe.Pointer, ps *C.cvoid, ks *C.cu8, n C.size_t) (r C.int) {
	defer fault(&r)
	sum := g2((*C.cvoid)(out))
	*sum = bls.G2Jac{}
	if n == 0 {
		return C.SB_OK
	}
	points := make([]bls.G2Affine, n)
	for i, p := range unsafe.Slice(g2(ps), n) {
		points[i] = affine2(&p)
	}
	if _, err := sum.MultiExp(points, scalars(ks, n), oneTask); err != nil {
		return C.SB_FAULT
	}
	return C.SB_OK
}

// HashToG1 and HashToG2 refuse an empty tag since v0.23.0, which the Plutus builtins allow. For that tag alone the
// hash is put together from the library's public steps: two field elements, each mapped into the group, and the sum.

//export sb_g1_hash
func sb_g1_hash(out unsafe.Pointer, msg *C.cu8, msgLen C.size_t, dst *C.cu8, dstLen C.size_t) (r C.int) {
	defer fault(&r)
	var a bls.G1Affine
	var err error
	if dstLen == 0 {
		var u []fp.Element
		if u, err = fp.Hash(bytes(msg, msgLen), nil, 2); err == nil {
			p, q := bls.MapToG1(u[0]), bls.MapToG1(u[1])
			a.Add(&p, &q)
		}
	} else {
		a, err = bls.HashToG1(bytes(msg, msgLen), bytes(dst, dstLen))
	}
	if err != nil {
		return C.SB_FAULT
	}
	g1((*C.cvoid)(out)).FromAffine(&a)
	return C.SB_OK
}

//export sb_g2_hash
func sb_g2_hash(out unsafe.Pointer, msg *C.cu8, msgLen C.size_t, dst *C.cu8, dstLen C.size_t) (r C.int) {
	defer fault(&r)
	var a bls.G2Affine
	var err error
	if dstLen == 0 {
		var u []fp.Element
		if u, err = fp.Hash(bytes(msg, msgLen), nil, 4); err == nil {
			p, q := bls.MapToG2(bls.E2{A0: u[0], A1: u[1]}), bls.MapToG2(bls.E2{A0: u[2], A1: u[3]})
			a.Add(&p, &q)
		}
	} else {
		a, err = bls.HashToG2(bytes(msg, msgLen), bytes(dst, dstLen))
	}
	if err != nil {
		return C.SB_FAULT
	}
	g2((*C.cvoid)(out)).FromAffine(&a)
	return C.SB_OK
}

//export sb_miller
func sb_miller(out unsafe.Pointer, p1, p2 *C.cvoid) (r C.int) {
	defer fault(&r)
	f, err := bls.MillerLoop([]bls.G1Affine{affine1(g1(p1))}, []bls.G2Affine{affine2(g2(p2))})
	if err != nil {
		return C.SB_FAULT
	}
	*gt((*C.cvoid)(out)) = f
	return C.SB_OK
}

//export sb_ml_mul
func sb_ml_mul(out unsafe.Pointer, a, b *C.cvoid) (r C.int) {
	defer fault(&r)
	gt((*C.cvoid)(out)).Mul(gt(a), gt(b))
	return C.SB_OK
}

// As blst does it: after the final exponentiation the conjugate is the inverse, so one exponentiation of
// conj(a) b is one exactly when a and b agree.

//export sb_final_verify
func sb_final_verify(a, b *C.cvoid) (r C.int) {
	defer fault(&r)
	var c, one bls.GT
	c.Conjugate(gt(a))
	f := bls.FinalExponentiation(&c, gt(b))
	return truth(f.Equal(one.SetOne()))
}
