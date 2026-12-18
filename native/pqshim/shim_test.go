// SPDX-License-Identifier: Apache-2.0

package main

import "testing"

func TestRecoveredTurnsAPanicIntoItsCode(t *testing.T) {
	verifier := func(fail bool) (rc int32) {
		defer recovered(&rc)
		if fail {
			panic("provider")
		}
		return 1
	}
	producer := func() (rc int64) {
		defer recovered(&rc)
		var none []byte
		return int64(none[3])
	}
	if got := verifier(true); got != codePanicked {
		t.Fatalf("a panicking verifier returned %d", got)
	}
	if got := verifier(false); got != 1 {
		t.Fatalf("a verifier that did not panic returned %d", got)
	}
	if got := producer(); got != codePanicked {
		t.Fatalf("a panicking producer returned %d", got)
	}
}
