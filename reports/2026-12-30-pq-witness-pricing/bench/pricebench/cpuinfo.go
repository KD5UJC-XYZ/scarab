// SPDX-License-Identifier: Apache-2.0
package main

import (
	"crypto/sha256"
	"fmt"
	"os"
	"runtime"
	"time"

	"golang.org/x/sys/cpu"
)

// cpuinfo prints, one "key value" per line, the processor features the timed libraries can use, as the CPU reports
// them: on amd64 the brand string and the SHA, SHA-512, AES, AVX2 and AVX-512F bits; on arm64 the SHA-2, SHA-512,
// SHA-3, AES and Advanced SIMD bits. GODEBUG is printed too: GODEBUG=cpu.sha=off (amd64) or cpu.sha2=off (arm64)
// makes Go's SHA-256 ignore the instructions without changing what the CPU reports (not on Windows, where Go reads
// GODEBUG too late for that); sha256_ns, the time of one SHA-256 of 64 bytes, shows whether it did.
func cpuinfo() {
	fmt.Printf("go %s\ngoos %s\ngoarch %s\nnumcpu %d\ngodebug %q\n", runtime.Version(), runtime.GOOS, runtime.GOARCH,
		runtime.NumCPU(), os.Getenv("GODEBUG"))
	switch runtime.GOARCH {
	case "amd64":
		fmt.Printf("brand %q\n", x86Brand())
		fmt.Printf("sha %t\nsha512 %t\n", x86SHA(), x86SHA512())
		fmt.Printf("aes %t\navx2 %t\navx512f %t\n", cpu.X86.HasAES, cpu.X86.HasAVX2, cpu.X86.HasAVX512F)
	case "arm64":
		fmt.Printf("sha2 %t\nsha512 %t\nsha3 %t\naes %t\nasimd %t\n", cpu.ARM64.HasSHA2, cpu.ARM64.HasSHA512,
			cpu.ARM64.HasSHA3, cpu.ARM64.HasAES, cpu.ARM64.HasASIMD)
	}
	fmt.Printf("sha256_ns %.1f\n", sha256ns())
}

func sha256ns() float64 {
	var b [64]byte
	n := 0
	start := time.Now()
	for time.Since(start) < 300*time.Millisecond {
		for i := 0; i < 1000; i++ {
			d := sha256.Sum256(b[:])
			copy(b[:32], d[:])
		}
		n += 1000
	}
	if b[0] == 0 && b[1] == 0 && b[2] == 0 {
		fmt.Fprintln(os.Stderr, "sha256 chain", b[3])
	}
	return float64(time.Since(start).Nanoseconds()) / float64(n)
}
