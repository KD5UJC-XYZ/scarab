// SPDX-License-Identifier: Apache-2.0

package main

import (
	"os"
	"os/exec"
	"testing"
)

func verifier(fail func()) int32 {
	return guarded(func() int32 {
		fail()
		return 1
	})
}

func TestGuardedTurnsAPanicIntoItsCode(t *testing.T) {
	producer := func() int64 {
		return guarded(func() int64 {
			var none []byte
			return int64(none[3])
		})
	}
	if got := verifier(func() { panic("provider") }); got != codePanicked {
		t.Fatalf("a panicking verifier returned %d", got)
	}
	if got := verifier(func() {}); got != 1 {
		t.Fatalf("a verifier that did not panic returned %d", got)
	}
	if got := producer(); got != codePanicked {
		t.Fatalf("a panicking producer returned %d", got)
	}
}

// With GODEBUG=panicnil=1 a recovered panic(nil) is a nil value. The setting is
// read at start, so the case runs in a second process of this test binary.
func TestGuardedTurnsANilPanicIntoItsCode(t *testing.T) {
	const child = "SCARAB_PQSHIM_NIL_PANIC"
	if os.Getenv(child) == "1" {
		var none any
		if got := verifier(func() { panic(none) }); got != codePanicked {
			t.Fatalf("a verifier that panicked with nil returned %d", got)
		}
		return
	}
	for _, setting := range []string{"panicnil=0", "panicnil=1"} {
		run := exec.Command(os.Args[0], "-test.run=^TestGuardedTurnsANilPanicIntoItsCode$", "-test.v")
		run.Env = append(os.Environ(), child+"=1", "GODEBUG="+setting)
		if out, err := run.CombinedOutput(); err != nil {
			t.Fatalf("under GODEBUG=%s: %v\n%s", setting, err, out)
		}
	}
}
