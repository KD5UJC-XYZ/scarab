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
	"math"
	"sync"
	"unsafe"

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
// key of a network, so it is derived once per seed. A network has one seed.
var (
	mu     sync.Mutex
	params = map[[pqcrypto.VRFSeedSize]byte]*pqcrypto.VRFParams{}
)

func vrfParams(seed []byte) *pqcrypto.VRFParams {
	var k [pqcrypto.VRFSeedSize]byte
	copy(k[:], seed)
	mu.Lock()
	defer mu.Unlock()
	p, ok := params[k]
	if !ok {
		p = pqcrypto.NewVRFParams(k)
		params[k] = p
	}
	return p
}

// AbiVersion changes whenever an exported signature or result code does.
const AbiVersion = 3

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
	return guarded(func() C.int {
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
	return guarded(func() C.long {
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
	return guarded(func() C.long {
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
	return guarded(func() C.int {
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
	return guarded(func() C.long {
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

// VRFParams.PublicKeyObject under the public setup of the 32-byte seed setup.
//
//export scarab_pq_vrf_public_key_object
func scarab_pq_vrf_public_key_object(setup *C.uint8_t, seed *C.uint8_t, out *C.uint8_t, outCap C.size_t) C.long {
	return guarded(func() C.long {
		var s [pqcrypto.VRFSeedSize]byte
		copy(s[:], bytesOf(seed, pqcrypto.VRFSeedSize))
		b, err := vrfParams(bytesOf(setup, pqcrypto.VRFSeedSize)).PublicKeyObject(s)
		if err != nil {
			return codeMalformed
		}
		return put(out, outCap, b)
	})
}

// Writes the output (VRFOutputSize bytes) to outValue and the proof object to outProof; returns the proof length.
//
//export scarab_pq_vrf_prove
func scarab_pq_vrf_prove(setup *C.uint8_t, seed *C.uint8_t, msg *C.uint8_t, msgLen C.size_t, outValue *C.uint8_t, outProof *C.uint8_t, proofCap C.size_t) C.long {
	return guarded(func() C.long {
		if !fits(msgLen) {
			return codeMalformed
		}
		var s [pqcrypto.VRFSeedSize]byte
		copy(s[:], bytesOf(seed, pqcrypto.VRFSeedSize))
		value, proof, err := vrfParams(bytesOf(setup, pqcrypto.VRFSeedSize)).Prove(s, bytesOf(msg, msgLen))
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
func scarab_pq_vrf_verify(setup *C.uint8_t, pk *C.uint8_t, pkLen C.size_t, msg *C.uint8_t, msgLen C.size_t, value *C.uint8_t, valueLen C.size_t, proof *C.uint8_t, proofLen C.size_t) C.int {
	return guarded(func() C.int {
		if !fits(pkLen, msgLen, valueLen, proofLen) {
			return codeMalformed
		}
		ok, err := vrfParams(bytesOf(setup, pqcrypto.VRFSeedSize)).Verify(bytesOf(pk, pkLen), bytesOf(msg, msgLen), bytesOf(value, valueLen), bytesOf(proof, proofLen))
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
