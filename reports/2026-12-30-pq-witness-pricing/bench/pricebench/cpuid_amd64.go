// SPDX-License-Identifier: Apache-2.0
package main

import "strings"

func cpuid(eaxArg, ecxArg uint32) (eax, ebx, ecx, edx uint32)

func x86SHA() bool {
	_, ebx, _, _ := cpuid(7, 0)
	return ebx&(1<<29) != 0
}

func x86SHA512() bool {
	eax, _, _, _ := cpuid(7, 1)
	return eax&1 != 0
}

func x86Brand() string {
	if max, _, _, _ := cpuid(0x80000000, 0); max < 0x80000004 {
		return "?"
	}
	var b []byte
	for leaf := uint32(0x80000002); leaf <= 0x80000004; leaf++ {
		a, bx, c, d := cpuid(leaf, 0)
		for _, r := range []uint32{a, bx, c, d} {
			b = append(b, byte(r), byte(r>>8), byte(r>>16), byte(r>>24))
		}
	}
	return strings.TrimSpace(strings.TrimRight(string(b), "\x00"))
}
