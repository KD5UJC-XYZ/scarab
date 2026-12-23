// SPDX-License-Identifier: Apache-2.0

package main

/*
#include <stdint.h>
#include <stddef.h>
*/
import "C"

import (
	"bytes"

	"github.com/pornin/go-fn-dsa/fndsa"
)

// FN-DSA-512 as go-fn-dsa computes it under gouroboros's KES leaf
// (kes/leaf.go: KeyGen of the 32-byte seed, Sign and Verify with no pre-hash),
// raw rather than in pqcrypto objects, with the signer's random input and the
// context given. Scarab's JVM signer is compared with these byte for byte; they
// are not counted in scarab_pq_stats, and no Scarab code but its tests calls
// them.

const fndsaLogN = 9

// fndsa.KeyGen(9) of a 32-byte seed read as the whole random input, as the KES
// leaf derives its key: the signing key into outSk (its length is the result)
// and the verifying key into outVk.
//
//export scarab_pq_fndsa_expand_key
func scarab_pq_fndsa_expand_key(seed *C.uint8_t, seedLen C.size_t, outSk *C.uint8_t, skCap C.size_t, outVk *C.uint8_t, vkCap C.size_t) C.long {
	return guarded(func() C.long {
		if !fits(seedLen) || seedLen != 32 {
			return codeMalformed
		}
		s := bytesOf(seed, seedLen)
		defer wipe(s)
		sk, vk, err := fndsa.KeyGen(fndsaLogN, bytes.NewReader(s))
		if err != nil {
			return codeMalformed
		}
		defer wipe(sk)
		if uint64(len(vk)) > uint64(vkCap) {
			return codeTooSmall
		}
		n := put(outSk, skCap, sk)
		if n < 0 {
			return n
		}
		put(outVk, vkCap, vk)
		return n
	})
}

// fndsa.Sign with no pre-hash and the domain-separation context ctx, its random
// source the entropy bytes (it reads 40 of them; fewer is codeMalformed).
//
//export scarab_pq_fndsa_sign_with
func scarab_pq_fndsa_sign_with(sk *C.uint8_t, skLen C.size_t, ctx *C.uint8_t, ctxLen C.size_t, msg *C.uint8_t, msgLen C.size_t, entropy *C.uint8_t, entropyLen C.size_t, out *C.uint8_t, outCap C.size_t) C.long {
	return guarded(func() C.long {
		if !fits(skLen, ctxLen, msgLen, entropyLen) {
			return codeMalformed
		}
		key := bytesOf(sk, skLen)
		defer wipe(key)
		sig, err := fndsa.Sign(bytes.NewReader(bytesOf(entropy, entropyLen)), key,
			fndsa.DomainContext(bytesOf(ctx, ctxLen)), 0, bytesOf(msg, msgLen))
		if err != nil {
			return codeMalformed
		}
		return put(out, outCap, sig)
	})
}

// fndsa.Verify with no pre-hash and the domain-separation context ctx.
//
//export scarab_pq_fndsa_verify
func scarab_pq_fndsa_verify(vk *C.uint8_t, vkLen C.size_t, ctx *C.uint8_t, ctxLen C.size_t, msg *C.uint8_t, msgLen C.size_t, sig *C.uint8_t, sigLen C.size_t) C.int {
	return guarded(func() C.int {
		if !fits(vkLen, ctxLen, msgLen, sigLen) {
			return codeMalformed
		}
		if fndsa.Verify(bytesOf(vk, vkLen), fndsa.DomainContext(bytesOf(ctx, ctxLen)), 0,
			bytesOf(msg, msgLen), bytesOf(sig, sigLen)) {
			return 1
		}
		return 0
	})
}
