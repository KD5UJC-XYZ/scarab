// SPDX-License-Identifier: Apache-2.0

// Command pqshim is built as a C shared library (-buildmode=c-shared) that
// exposes the post-quantum primitives of Dingo's prototype to Scarab's JVM:
// the pqcrypto package of github.com/blinklabs-io/gouroboros at the revision
// go.mod pins. It adds no cryptography of its own. Scarab loads it through the
// JDK's foreign function API (crypto: xyz.kd5ujc.scarab.crypto.pq.PqShim).
//
// Every function takes pointers with explicit lengths, copies its inputs and
// writes results into buffers of the caller. Verifiers return 1 (valid), 0
// (well formed, not valid) or -1 (malformed: pqcrypto returned an error, or an
// input is longer than a C int counts). Functions that produce bytes return
// their length, -1 as the verifiers do, or -2 when the caller's buffer is too
// small. Every function returns -3 when the Go code under it panicked: the
// panic is recovered here, since one that crossed into C would end the
// process, and it is a defect of the provider, never a verdict on the input.
package main

/*
#include <stdint.h>
#include <stddef.h>
*/
import "C"

import (
	"encoding/binary"
	"math"
	"runtime/cgo"
	"sync/atomic"
	"time"
	"unsafe"

	"github.com/blinklabs-io/gouroboros/kes"
	"github.com/blinklabs-io/gouroboros/pqcrypto"
)

const (
	codeMalformed = -1
	codeTooSmall  = -2
	codePanicked  = -3
)

// guarded runs the body of an export and returns its result, or codePanicked
// when the body did not return: whatever it panicked with, a nil value under
// GODEBUG=panicnil=1 included, the result does not depend on what is recovered.
func guarded[T ~int32 | ~int64](body func() T) (rc T) {
	completed := false
	defer func() {
		if !completed {
			_ = recover()
			rc = codePanicked
		}
	}()
	rc = body()
	completed = true
	return rc
}

// fits reports whether every length can be handed to C.GoBytes, which counts
// in a C int.
func fits(lengths ...C.size_t) bool {
	for _, n := range lengths {
		if uint64(n) > math.MaxInt32 {
			return false
		}
	}
	return true
}

// bytesOf copies n bytes; the caller has checked n with fits.
func bytesOf(p *C.uint8_t, n C.size_t) []byte {
	return C.GoBytes(unsafe.Pointer(p), C.int(n))
}

func put(out *C.uint8_t, outCap C.size_t, b []byte) C.long {
	if uint64(len(b)) > uint64(outCap) {
		return codeTooSmall
	}
	copy(unsafe.Slice((*byte)(unsafe.Pointer(out)), len(b)), b)
	return C.long(len(b))
}

// The public setup of a seed is expensive to derive and is the same for every
// key of a network. Its caller owns it: scarab_pq_vrf_setup_new derives one and
// returns its handle, scarab_pq_vrf_setup_free releases it, and the library
// keeps none of its own. A handle that was released, or never given out,
// panics in setupOf, which the export reports as codePanicked.
func setupOf(handle C.long) *pqcrypto.VRFParams {
	return cgo.Handle(handle).Value().(*pqcrypto.VRFParams)
}

// wipe zeroes a copy of secret bytes this library made.
func wipe(b []byte) {
	for i := range b {
		b[i] = 0
	}
}

// kesKey is the key of the scheme alg names that a key file holds: its period
// and its secret key data (SumScheme.SecretKeyFromBytes).
func kesKey(alg C.uint16_t, period C.uint64_t, data []byte) (*kes.SumSecretKey, bool) {
	scheme, known := pqcrypto.KESSchemeOf(pqcrypto.AlgID(alg))
	if !known {
		return nil, false
	}
	sk, err := scheme.SecretKeyFromBytes(uint64(period), data)
	if err != nil {
		return nil, false
	}
	return sk, true
}

// The operations whose calls are counted and timed (scarab_pq_stats), in the
// order of the pairs that export writes. verifyObject is split by the
// algorithm its key object names, since a network verifies with more than one.
const (
	opVerifyMLDSA44 = iota
	opVerifyFNDSA512
	opVerifyOther
	opPublicKeyObject
	opSignObject
	opKESVerify
	opKESSignAt
	opKESKeyGenerate
	opKESKeyRoot
	opKESKeySign
	opKESKeyUpdate
	opVRFSetupNew
	opVRFPublicKey
	opVRFProve
	opVRFVerify
	opCount
)

// The calls of each operation and the nanoseconds they took, since the library
// was loaded. Measuring adds two readings of the monotonic clock and two atomic
// additions to a call; it reads and changes nothing a call computes.
var stats [opCount]struct {
	calls atomic.Uint64
	nanos atomic.Uint64
}

// timed is guarded, counted and timed under the operation op.
func timed[T ~int32 | ~int64](op int, body func() T) T {
	began := time.Now()
	rc := guarded(body)
	stats[op].nanos.Add(uint64(time.Since(began)))
	stats[op].calls.Add(1)
	return rc
}

// verifyOp is the operation a verification under the key object pk counts as.
func verifyOp(pk *C.uint8_t, pkLen C.size_t) int {
	if uint64(pkLen) < 3 {
		return opVerifyOther
	}
	head := unsafe.Slice((*byte)(unsafe.Pointer(pk)), 3)
	switch pqcrypto.AlgID(binary.BigEndian.Uint16(head[1:3])) {
	case pqcrypto.AlgMLDSA44:
		return opVerifyMLDSA44
	case pqcrypto.AlgFNDSA512:
		return opVerifyFNDSA512
	default:
		return opVerifyOther
	}
}

// AbiVersion changes whenever an exported signature or result code does.
const AbiVersion = 5

// scarab_pq_stats writes, for each operation in the order of the op constants,
// its calls and its nanoseconds as two uint64 in the machine's byte order, and
// returns the number of operations; -2 when out holds fewer than that many
// pairs.
//
//export scarab_pq_stats
func scarab_pq_stats(out *C.uint64_t, outCap C.size_t) C.long {
	return guarded(func() C.long {
		if uint64(outCap) < 2*opCount {
			return codeTooSmall
		}
		pairs := unsafe.Slice((*uint64)(unsafe.Pointer(out)), 2*opCount)
		for i := range stats {
			pairs[2*i] = stats[i].calls.Load()
			pairs[2*i+1] = stats[i].nanos.Load()
		}
		return opCount
	})
}

//export scarab_pq_abi_version
func scarab_pq_abi_version() C.int {
	return guarded(func() C.int {
		return AbiVersion
	})
}

// pqcrypto.VerifyObject: a signature object over msg under a key object.
//
//export scarab_pq_verify_object
func scarab_pq_verify_object(pk *C.uint8_t, pkLen C.size_t, msg *C.uint8_t, msgLen C.size_t, sig *C.uint8_t, sigLen C.size_t) C.int {
	return timed(verifyOp(pk, pkLen), func() C.int {
		if !fits(pkLen, msgLen, sigLen) {
			return codeMalformed
		}
		ok, err := pqcrypto.VerifyObject(bytesOf(pk, pkLen), bytesOf(msg, msgLen), bytesOf(sig, sigLen))
		if err != nil {
			return codeMalformed
		}
		if ok {
			return 1
		}
		return 0
	})
}

// pqcrypto.PublicKeyObject: the key object of a signature scheme's seed.
//
//export scarab_pq_public_key_object
func scarab_pq_public_key_object(alg C.uint16_t, seed *C.uint8_t, seedLen C.size_t, out *C.uint8_t, outCap C.size_t) C.long {
	return timed(opPublicKeyObject, func() C.long {
		if !fits(seedLen) {
			return codeMalformed
		}
		b, err := pqcrypto.PublicKeyObject(pqcrypto.AlgID(alg), bytesOf(seed, seedLen))
		if err != nil {
			return codeMalformed
		}
		return put(out, outCap, b)
	})
}

// pqcrypto.SignObject.
//
//export scarab_pq_sign_object
func scarab_pq_sign_object(alg C.uint16_t, seed *C.uint8_t, seedLen C.size_t, msg *C.uint8_t, msgLen C.size_t, out *C.uint8_t, outCap C.size_t) C.long {
	return timed(opSignObject, func() C.long {
		if !fits(seedLen, msgLen) {
			return codeMalformed
		}
		b, err := pqcrypto.SignObject(pqcrypto.AlgID(alg), bytesOf(seed, seedLen), bytesOf(msg, msgLen))
		if err != nil {
			return codeMalformed
		}
		return put(out, outCap, b)
	})
}

// pqcrypto.KESVerifyObject: vk is the raw 32-byte root key, period the
// evolution relative to the operational certificate's start.
//
//export scarab_pq_kes_verify_object
func scarab_pq_kes_verify_object(vk *C.uint8_t, vkLen C.size_t, period C.uint64_t, msg *C.uint8_t, msgLen C.size_t, sig *C.uint8_t, sigLen C.size_t) C.int {
	return timed(opKESVerify, func() C.int {
		if !fits(vkLen, msgLen, sigLen) {
			return codeMalformed
		}
		ok, err := pqcrypto.KESVerifyObject(bytesOf(vk, vkLen), uint64(period), bytesOf(msg, msgLen), bytesOf(sig, sigLen))
		if err != nil {
			return codeMalformed
		}
		if ok {
			return 1
		}
		return 0
	})
}

// Derives the key of a 32-byte seed in the KES scheme alg names
// (pqcrypto.KESSchemeOf), evolves it to period and signs msg (SumScheme.KeyGen
// and Update, pqcrypto.KESSignObject).
// It writes the raw 32-byte root key to outVk and the signature object to
// outSig, and returns the signature's length. The key is derived anew on every
// call: this serves checks and tests, not a block producer.
//
//export scarab_pq_kes_sign_at
func scarab_pq_kes_sign_at(alg C.uint16_t, seed *C.uint8_t, seedLen C.size_t, period C.uint64_t, msg *C.uint8_t, msgLen C.size_t, outVk *C.uint8_t, outSig *C.uint8_t, sigCap C.size_t) C.long {
	return timed(opKESSignAt, func() C.long {
		if !fits(seedLen, msgLen) {
			return codeMalformed
		}
		scheme, known := pqcrypto.KESSchemeOf(pqcrypto.AlgID(alg))
		if !known {
			return codeMalformed
		}
		sk, vk, err := scheme.KeyGen(bytesOf(seed, seedLen))
		if err != nil {
			return codeMalformed
		}
		for sk.Period < uint64(period) {
			sk, err = scheme.Update(sk)
			if err != nil {
				return codeMalformed
			}
		}
		defer sk.Zeroize()
		sig, err := pqcrypto.KESSignObject(sk, sk.Period, bytesOf(msg, msgLen))
		if err != nil {
			return codeMalformed
		}
		if put(outVk, C.size_t(len(vk)), vk) < 0 {
			return codeMalformed
		}
		return put(outSig, sigCap, sig)
	})
}

// The secret key data of the period-0 key of a 32-byte seed in the KES scheme
// alg names (SumScheme.KeyGen): what a key file holds beside the period 0.
//
//export scarab_pq_kes_key_generate
func scarab_pq_kes_key_generate(alg C.uint16_t, seed *C.uint8_t, seedLen C.size_t, out *C.uint8_t, outCap C.size_t) C.long {
	return timed(opKESKeyGenerate, func() C.long {
		if !fits(seedLen) {
			return codeMalformed
		}
		scheme, known := pqcrypto.KESSchemeOf(pqcrypto.AlgID(alg))
		if !known {
			return codeMalformed
		}
		s := bytesOf(seed, seedLen)
		defer wipe(s)
		sk, _, err := scheme.KeyGen(s)
		if err != nil {
			return codeMalformed
		}
		defer sk.Zeroize()
		return put(out, outCap, sk.Data)
	})
}

// The raw 32-byte root key of a stored KES key (SumSecretKey.PublicKey).
//
//export scarab_pq_kes_key_root
func scarab_pq_kes_key_root(alg C.uint16_t, period C.uint64_t, data *C.uint8_t, dataLen C.size_t, out *C.uint8_t, outCap C.size_t) C.long {
	return timed(opKESKeyRoot, func() C.long {
		if !fits(dataLen) {
			return codeMalformed
		}
		d := bytesOf(data, dataLen)
		defer wipe(d)
		sk, ok := kesKey(alg, period, d)
		if !ok {
			return codeMalformed
		}
		defer sk.Zeroize()
		return put(out, outCap, sk.PublicKey())
	})
}

// The signature object of msg by a stored KES key at its period
// (pqcrypto.KESSignObject).
//
//export scarab_pq_kes_key_sign
func scarab_pq_kes_key_sign(alg C.uint16_t, period C.uint64_t, data *C.uint8_t, dataLen C.size_t, msg *C.uint8_t, msgLen C.size_t, out *C.uint8_t, outCap C.size_t) C.long {
	return timed(opKESKeySign, func() C.long {
		if !fits(dataLen, msgLen) {
			return codeMalformed
		}
		d := bytesOf(data, dataLen)
		defer wipe(d)
		sk, ok := kesKey(alg, period, d)
		if !ok {
			return codeMalformed
		}
		defer sk.Zeroize()
		sig, err := pqcrypto.KESSignObject(sk, sk.Period, bytesOf(msg, msgLen))
		if err != nil {
			return codeMalformed
		}
		return put(out, outCap, sig)
	})
}

// The secret key data of a stored KES key evolved to the next period
// (SumScheme.Update); an exhausted key is malformed input.
//
//export scarab_pq_kes_key_update
func scarab_pq_kes_key_update(alg C.uint16_t, period C.uint64_t, data *C.uint8_t, dataLen C.size_t, out *C.uint8_t, outCap C.size_t) C.long {
	return timed(opKESKeyUpdate, func() C.long {
		if !fits(dataLen) {
			return codeMalformed
		}
		d := bytesOf(data, dataLen)
		defer wipe(d)
		sk, ok := kesKey(alg, period, d)
		if !ok {
			return codeMalformed
		}
		evolved, err := sk.Scheme().Update(sk)
		if err != nil {
			sk.Zeroize()
			return codeMalformed
		}
		defer evolved.Zeroize()
		return put(out, outCap, evolved.Data)
	})
}

// pqcrypto.NewVRFParams: the public setup of the 32-byte seed, as a handle its
// caller releases with scarab_pq_vrf_setup_free.
//
//export scarab_pq_vrf_setup_new
func scarab_pq_vrf_setup_new(seed *C.uint8_t) C.long {
	return timed(opVRFSetupNew, func() C.long {
		var k [pqcrypto.VRFSeedSize]byte
		copy(k[:], bytesOf(seed, pqcrypto.VRFSeedSize))
		return C.long(cgo.NewHandle(pqcrypto.NewVRFParams(k)))
	})
}

// Releases a setup; its handle is not used again.
//
//export scarab_pq_vrf_setup_free
func scarab_pq_vrf_setup_free(setup C.long) C.int {
	return guarded(func() C.int {
		_ = setupOf(setup)
		cgo.Handle(setup).Delete()
		return 0
	})
}

// VRFParams.PublicKeyObject under the setup.
//
//export scarab_pq_vrf_public_key_object
func scarab_pq_vrf_public_key_object(setup C.long, seed *C.uint8_t, out *C.uint8_t, outCap C.size_t) C.long {
	return timed(opVRFPublicKey, func() C.long {
		var s [pqcrypto.VRFSeedSize]byte
		copy(s[:], bytesOf(seed, pqcrypto.VRFSeedSize))
		defer wipe(s[:])
		b, err := setupOf(setup).PublicKeyObject(s)
		if err != nil {
			return codeMalformed
		}
		return put(out, outCap, b)
	})
}

// VRFParams.Prove: writes the output (VRFOutputSize bytes) to outValue and the
// proof object to outProof; returns the proof length. The proof is randomised.
//
//export scarab_pq_vrf_prove
func scarab_pq_vrf_prove(setup C.long, seed *C.uint8_t, msg *C.uint8_t, msgLen C.size_t, outValue *C.uint8_t, outProof *C.uint8_t, proofCap C.size_t) C.long {
	return timed(opVRFProve, func() C.long {
		if !fits(msgLen) {
			return codeMalformed
		}
		var s [pqcrypto.VRFSeedSize]byte
		copy(s[:], bytesOf(seed, pqcrypto.VRFSeedSize))
		defer wipe(s[:])
		value, proof, err := setupOf(setup).Prove(s, bytesOf(msg, msgLen))
		if err != nil {
			return codeMalformed
		}
		if put(outValue, C.size_t(pqcrypto.VRFOutputSize), value) < 0 {
			return codeMalformed
		}
		return put(outProof, proofCap, proof)
	})
}

// VRFParams.Verify: the 128-byte output value and the proof object over msg
// under the key object pk.
//
//export scarab_pq_vrf_verify
func scarab_pq_vrf_verify(setup C.long, pk *C.uint8_t, pkLen C.size_t, msg *C.uint8_t, msgLen C.size_t, value *C.uint8_t, valueLen C.size_t, proof *C.uint8_t, proofLen C.size_t) C.int {
	return timed(opVRFVerify, func() C.int {
		if !fits(pkLen, msgLen, valueLen, proofLen) {
			return codeMalformed
		}
		ok, err := setupOf(setup).Verify(bytesOf(pk, pkLen), bytesOf(msg, msgLen), bytesOf(value, valueLen), bytesOf(proof, proofLen))
		if err != nil {
			return codeMalformed
		}
		if ok {
			return 1
		}
		return 0
	})
}

func main() {}
