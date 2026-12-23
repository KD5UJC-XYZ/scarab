// SPDX-License-Identifier: Apache-2.0

package main

/*
#include <stdint.h>
#include <stddef.h>
*/
import "C"

import (
	"github.com/blinklabs-io/gouroboros/kes"
)

// keyExpander is the method by which gouroboros's FN-DSA-512 leaf derives its
// signing and verifying keys from a leaf seed (kes/leaf.go:118-121).
type keyExpander interface {
	ExpandKey(seed []byte) ([]byte, []byte, error)
}

// scarab_pq_fndsa_keygen writes the FN-DSA-512 signing key (1345 bytes) and
// verifying key (897 bytes) that kes.FNDSA512Leaf derives from a seed, which is
// go-fn-dsa's KeyGen(9, seed). It is the oracle of the differential tests of
// Scarab's JVM key generation; no node calls it, and it is not counted in
// scarab_pq_stats. It returns the signing key's length, -1 for a seed the leaf
// refuses, -2 when either buffer is too small, -3 on a panic.
//
//export scarab_pq_fndsa_keygen
func scarab_pq_fndsa_keygen(seed *C.uint8_t, seedLen C.size_t, outSk *C.uint8_t, skCap C.size_t, outVk *C.uint8_t, vkCap C.size_t) C.long {
	return guarded(func() C.long {
		if !fits(seedLen) {
			return codeMalformed
		}
		expander, ok := kes.FNDSA512Leaf.(keyExpander)
		if !ok {
			return codeMalformed
		}
		sk, vk, err := expander.ExpandKey(bytesOf(seed, seedLen))
		defer wipe(sk)
		if err != nil {
			return codeMalformed
		}
		if uint64(len(sk)) > uint64(skCap) || uint64(len(vk)) > uint64(vkCap) {
			return codeTooSmall
		}
		put(outVk, vkCap, vk)
		return put(outSk, skCap, sk)
	})
}
