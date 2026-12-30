// SPDX-License-Identifier: Apache-2.0
// pricebench: verification time of the native witness schemes in the Go libraries Dingo 14accd2 calls
// (gouroboros 30c41160 pqcrypto, its Ed25519 witness verifier, and Go's crypto/ed25519 beside them).
//
//	pricebench gen -n N -out vectors.tsv
//	    N keys per scheme, each signing one random 32-byte message; writes "alg pk msg sig" (hex) per line:
//	    public keys, messages and signatures only, the seeds are not kept.
//	pricebench bench -vec vectors.tsv -proc ID -warmup-s S -rounds R -sample-ms M -out rows.tsv
//	    S seconds of warm-up, then R rounds; each round takes every (scheme, mode) once, in an order rotated
//	    every round, and times one sample of k whole passes over that scheme's vectors (k fixed in warm-up to
//	    target M ms a sample, with at least one pass). Every call must verify; one that does not ends the run.
//	pricebench cpuinfo
//	    the processor features the libraries can use, as the CPU reports them (cpuinfo.go).
//
// Modes: verify = the call the witness rule makes (pqcrypto.VerifyObject; for Ed25519 the node's
// VerifyVKeySignature, and Go's crypto/ed25519.Verify as a separate scheme); witness = the rule's whole check
// of one witness: both objects' kind checks, VerifyObject and the Blake2b-224 key hash
// (ValidatePQWitnesses, ledger/common/pq.go:92-120; the key hash as required signers use it).
package main

import (
	"bufio"
	"crypto/ed25519"
	"crypto/rand"
	"encoding/hex"
	"flag"
	"fmt"
	"os"
	"runtime"
	"sort"
	"strings"
	"time"

	lcommon "github.com/blinklabs-io/gouroboros/ledger/common"
	"github.com/blinklabs-io/gouroboros/pqcrypto"
)

var pqAlgs = []struct {
	name string
	id   pqcrypto.AlgID
}{
	{"mldsa44", pqcrypto.AlgMLDSA44},
	{"mldsa65", pqcrypto.AlgMLDSA65},
	{"mldsa87", pqcrypto.AlgMLDSA87},
	{"slhdsa128s", pqcrypto.AlgSLHDSASHA2128s},
	{"fndsa512", pqcrypto.AlgFNDSA512},
}

type vec struct{ pk, msg, sig []byte }

func die(f string, a ...any) { fmt.Fprintf(os.Stderr, f+"\n", a...); os.Exit(1) }

func random(n int) []byte {
	b := make([]byte, n)
	if _, err := rand.Read(b); err != nil {
		die("rand: %v", err)
	}
	return b
}

func gen(args []string) {
	fs := flag.NewFlagSet("gen", flag.ExitOnError)
	n := fs.Int("n", 64, "keys per scheme")
	out := fs.String("out", "", "vectors file")
	_ = fs.Parse(args)
	f, err := os.Create(*out)
	if err != nil {
		die("%v", err)
	}
	w := bufio.NewWriter(f)
	for i := 0; i < *n; i++ {
		pub, priv, err := ed25519.GenerateKey(rand.Reader)
		if err != nil {
			die("%v", err)
		}
		m := random(32)
		fmt.Fprintf(w, "ed25519\t%x\t%x\t%x\n", pub, m, ed25519.Sign(priv, m))
	}
	for _, a := range pqAlgs {
		s, err := pqcrypto.Scheme(a.id)
		if err != nil {
			die("%v", err)
		}
		for i := 0; i < *n; i++ {
			seed := random(s.SeedSize())
			pk, err := pqcrypto.PublicKeyObject(a.id, seed)
			if err != nil {
				die("%v", err)
			}
			m := random(32)
			sig, err := pqcrypto.SignObject(a.id, seed, m)
			if err != nil {
				die("%v", err)
			}
			fmt.Fprintf(w, "%s\t%x\t%x\t%x\n", a.name, pk, m, sig)
		}
		fmt.Fprintf(os.Stderr, "%s: %d vectors\n", a.name, *n)
	}
	if err := w.Flush(); err != nil {
		die("%v", err)
	}
	_ = f.Close()
}

func load(path string) map[string][]vec {
	raw, err := os.ReadFile(path)
	if err != nil {
		die("%v", err)
	}
	out := map[string][]vec{}
	for _, line := range strings.Split(strings.TrimSpace(string(raw)), "\n") {
		p := strings.Split(line, "\t")
		if len(p) != 4 {
			die("bad line")
		}
		var v vec
		var e1, e2, e3 error
		v.pk, e1 = hex.DecodeString(p[1])
		v.msg, e2 = hex.DecodeString(p[2])
		v.sig, e3 = hex.DecodeString(p[3])
		if e1 != nil || e2 != nil || e3 != nil || len(v.msg) != 32 {
			die("bad vector")
		}
		out[p[0]] = append(out[p[0]], v)
		if p[0] == "ed25519" {
			out["ed25519-go"] = append(out["ed25519-go"], v)
		}
	}
	return out
}

var sink int

// one call of scheme alg in mode on v; false if it did not verify
func call(alg, mode string, v vec) bool {
	switch alg {
	case "ed25519":
		ok := lcommon.VerifyVKeySignature(v.pk, v.sig, v.msg) == nil
		if mode == "witness" {
			h := lcommon.Blake2b224Hash(v.pk)
			sink += int(h[0])
		}
		return ok
	case "ed25519-go":
		ok := ed25519.Verify(v.pk, v.msg, v.sig)
		if mode == "witness" {
			h := lcommon.Blake2b224Hash(v.pk)
			sink += int(h[0])
		}
		return ok
	}
	if mode == "witness" {
		if !pqcrypto.IsSignaturePublicKeyObject(v.pk) || !pqcrypto.IsSignatureObject(v.sig) {
			return false
		}
		ok, err := pqcrypto.VerifyObject(v.pk, v.msg, v.sig)
		h := lcommon.Blake2b224Hash(v.pk)
		sink += int(h[0])
		return ok && err == nil
	}
	ok, err := pqcrypto.VerifyObject(v.pk, v.msg, v.sig)
	return ok && err == nil
}

// passes over vs; returns the elapsed nanoseconds
func sample(alg, mode string, vs []vec, passes int) int64 {
	t0 := time.Now()
	for p := 0; p < passes; p++ {
		for _, v := range vs {
			if !call(alg, mode, v) {
				die("%s %s: a vector did not verify", alg, mode)
			}
		}
	}
	return time.Since(t0).Nanoseconds()
}

func cpuModel() string {
	raw, err := os.ReadFile("/proc/cpuinfo")
	if err != nil {
		return "?"
	}
	for _, l := range strings.Split(string(raw), "\n") {
		if strings.HasPrefix(l, "model name") {
			return strings.TrimSpace(strings.SplitN(l, ":", 2)[1])
		}
	}
	return "?"
}

func bench(args []string) {
	fs := flag.NewFlagSet("bench", flag.ExitOnError)
	vecs := fs.String("vec", "", "vectors file")
	proc := fs.String("proc", "1", "process id for the rows")
	warm := fs.Float64("warmup-s", 10, "warm-up seconds")
	rounds := fs.Int("rounds", 30, "measured rounds")
	ms := fs.Float64("sample-ms", 20, "target sample length")
	out := fs.String("out", "", "rows file (appended)")
	_ = fs.Parse(args)
	vs := load(*vecs)
	algs := []string{"ed25519", "ed25519-go"}
	for _, a := range pqAlgs {
		algs = append(algs, a.name)
	}
	type job struct{ alg, mode string }
	var jobs []job
	for _, a := range algs {
		if len(vs[a]) == 0 {
			die("no vectors for %s", a)
		}
		for _, m := range []string{"verify", "witness"} {
			jobs = append(jobs, job{a, m})
		}
	}
	// warm-up: one pass per job, rotated, until the time is spent; per-call times decide each job's passes
	per := map[job][]float64{}
	end := time.Now().Add(time.Duration(*warm * float64(time.Second)))
	for r := 0; time.Now().Before(end) || r < 3; r++ {
		for i := range jobs {
			j := jobs[(i+r)%len(jobs)]
			ns := sample(j.alg, j.mode, vs[j.alg], 1)
			per[j] = append(per[j], float64(ns)/float64(len(vs[j.alg])))
		}
	}
	passes := map[job]int{}
	for _, j := range jobs {
		xs := per[j]
		sort.Float64s(xs)
		med := xs[len(xs)/2]
		k := int(*ms * 1e6 / (med * float64(len(vs[j.alg]))))
		passes[j] = max(1, k)
	}
	f, err := os.OpenFile(*out, os.O_CREATE|os.O_APPEND|os.O_WRONLY, 0o644)
	if err != nil {
		die("%v", err)
	}
	w := bufio.NewWriter(f)
	start := time.Now().UTC().Format(time.RFC3339)
	fmt.Fprintf(os.Stderr, "go %s GOMAXPROCS %d NumCPU %d cpu %q start %s\n", runtime.Version(), runtime.GOMAXPROCS(0),
		runtime.NumCPU(), cpuModel(), start)
	for r := 0; r < *rounds; r++ {
		for i := range jobs {
			j := jobs[(i+r)%len(jobs)]
			n := passes[j] * len(vs[j.alg])
			ns := sample(j.alg, j.mode, vs[j.alg], passes[j])
			fmt.Fprintf(w, "dingo-go\t%s\t%d\t%s\t%s\t%d\t%d\t%.3f\n", *proc, r, j.alg, j.mode, n, ns, float64(ns)/float64(n)/1000)
		}
	}
	if err := w.Flush(); err != nil {
		die("%v", err)
	}
	_ = f.Close()
	fmt.Fprintf(os.Stderr, "done proc %s rounds %d sink %d end %s\n", *proc, *rounds, sink, time.Now().UTC().Format(time.RFC3339))
}

func main() {
	if len(os.Args) < 2 {
		die("pricebench gen|bench|cpuinfo ...")
	}
	switch os.Args[1] {
	case "gen":
		gen(os.Args[2:])
	case "bench":
		bench(os.Args[2:])
	case "cpuinfo":
		cpuinfo()
	default:
		die("pricebench gen|bench|cpuinfo ...")
	}
}
