// fndsaplutus: the evaluation harness of the FN-DSA-512 Plutus prototype (2026-12-28), a copy of the split ML-DSA
// prototype's harness (mldsasplit, 2026-12-25) with the fndsa command added (fndsa.go). plutigo is the evaluator Dingo runs; every closed program can
// also be written out for Scarab's evaluator.
//
//	mldsasplit gen -alg 44|65 -kind bare32|barevar|tamper -n N -seed S -out CASES.tsv
//	mldsasplit batch -program P.flat.hex -jobs JOBS.tsv -out OUT.tsv [-closed-out CLOSED.tsv] [-ledger] -costs C -j 4
//	    JOBS.tsv: id, expect, args; args comma-separated: b:HEX (Data B), d:CBORHEX (Data), x:HEX (bytestring), i:INT.
//	    -ledger: for a one-argument (d:) job, also gouroboros's PlutusV3Script.EvaluateContextWithLogs (Dingo's path).
//	mldsasplit encode -in P.uplc -out P.flat.hex      textual UPLC (named) to flat
//	mldsasplit apply -f F.flat.hex -a A.flat.hex -out O.flat.hex   [F A] as one program; prints size and V3 hash
//	mldsasplit info -program P.flat.hex                 size, witness size, V3 script hash
package main

import (
	"bufio"
	"context"
	"crypto/mldsa"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"math/big"
	"math/rand/v2"
	"os"
	"strconv"
	"strings"
	"sync"
	"time"

	lcommon "github.com/blinklabs-io/gouroboros/ledger/common"
	"github.com/blinklabs-io/plutigo/cek"
	"github.com/blinklabs-io/plutigo/data"
	"github.com/blinklabs-io/plutigo/lang"
	"github.com/blinklabs-io/plutigo/syn"
	"github.com/fxamacker/cbor/v2"
	"golang.org/x/crypto/blake2b"
)

func main() {
	if len(os.Args) < 2 {
		fmt.Fprintln(os.Stderr, "usage: mldsasplit gen|batch|encode|apply|info|ctx ...")
		os.Exit(2)
	}
	var err error
	switch os.Args[1] {
	case "gen":
		err = cmdGen(os.Args[2:])
	case "batch":
		err = cmdBatch(os.Args[2:])
	case "encode":
		err = cmdEncode(os.Args[2:])
	case "apply":
		err = cmdApply(os.Args[2:])
	case "info":
		err = cmdInfo(os.Args[2:])
	case "ctx":
		err = cmdCtx(os.Args[2:])
	case "vectors":
		err = cmdVectors(os.Args[2:])
	case "fndsa":
		err = cmdFnDsa(os.Args[2:])
	default:
		err = fmt.Errorf("unknown command %q", os.Args[1])
	}
	if err != nil {
		fmt.Fprintln(os.Stderr, "error:", err)
		os.Exit(1)
	}
}

func readHex(path string) ([]byte, error) {
	b, err := os.ReadFile(path)
	if err != nil {
		return nil, err
	}
	var sb strings.Builder
	for _, c := range string(b) {
		if strings.ContainsRune("0123456789abcdefABCDEF", c) {
			sb.WriteRune(c)
		}
	}
	return hex.DecodeString(sb.String())
}

func blake2b224(b []byte) []byte {
	h, _ := blake2b.New(28, nil)
	h.Write(b)
	return h.Sum(nil)
}

func blake2b256(b []byte) []byte {
	s := blake2b.Sum256(b)
	return s[:]
}

// scriptHash is the ledger's hash of a Plutus V3 script: blake2b-224 of 0x03 and the script as the witness holds it
// (a CBOR byte string around flat).
func scriptHash(flat []byte) ([]byte, []byte, error) {
	cb, err := cbor.Marshal(flat)
	if err != nil {
		return nil, nil, err
	}
	return blake2b224(append([]byte{0x03}, cb...)), cb, nil
}

func params(alg string) (mldsa.Parameters, error) {
	switch alg {
	case "44":
		return mldsa.MLDSA44(), nil
	case "65":
		return mldsa.MLDSA65(), nil
	}
	return mldsa.Parameters{}, fmt.Errorf("unknown -alg %q", alg)
}

func seedFor(seed string, what string, i int) []byte {
	s := sha256.Sum256([]byte(fmt.Sprintf("mldsa-split|%s|%s|%d", seed, what, i)))
	return s[:]
}

func randBytes(r *rand.Rand, n int) []byte {
	b := make([]byte, n)
	for i := range b {
		b[i] = byte(r.UintN(256))
	}
	return b
}

func flipBit(b []byte, r *rand.Rand, lo, hi int) []byte {
	c := append([]byte(nil), b...)
	pos := lo + r.IntN(hi-lo)
	c[pos] ^= 1 << r.UintN(8)
	return c
}

func goVerify(p mldsa.Parameters, pk, msg, sig []byte) bool {
	k, err := mldsa.NewPublicKey(p, pk)
	if err != nil {
		return false
	}
	return mldsa.Verify(k, msg, sig, nil) == nil
}

// cmdGen writes keys, messages and signatures (Go crypto/mldsa, FIPS 204 pure mode, empty context, deterministic
// signing, keys from 32-byte seeds sha256("mldsa-split|SEED|key|i")). kind tamper: one change per case, cycling
// through c-tilde bit, z bit, hint bit, message bit, another key's signature, pk t1 bit; each checked false in Go.
func cmdGen(args []string) error {
	fs := flag.NewFlagSet("gen", flag.ExitOnError)
	alg := fs.String("alg", "44", "44 or 65")
	kind := fs.String("kind", "bare32", "bare32, barevar or tamper")
	n := fs.Int("n", 100, "cases")
	seed := fs.String("seed", "", "set seed")
	out := fs.String("out", "", "cases TSV")
	_ = fs.Parse(args)
	if *seed == "" {
		return errors.New("-seed is required")
	}
	p, err := params(*alg)
	if err != nil {
		return err
	}
	ctLen, zLen := 32, 4*576 // ML-DSA-44
	if *alg == "65" {
		ctLen, zLen = 48, 5*640
	}
	rs := sha256.Sum256([]byte("mldsa-split|" + *seed + "|rng"))
	r := rand.New(rand.NewChaCha8(rs))
	f, err := os.Create(*out)
	if err != nil {
		return err
	}
	defer f.Close()
	w := bufio.NewWriter(f)
	fmt.Fprintln(w, "id\talg\texpect\tnote\tpk\tmsg\tsig")
	for i := 0; i < *n; i++ {
		sk, err := mldsa.NewPrivateKey(p, seedFor(*seed, "key", i))
		if err != nil {
			return err
		}
		pk := sk.PublicKey().Bytes()
		var msg []byte
		if *kind == "barevar" {
			msg = randBytes(r, r.IntN(1025))
		} else {
			msg = randBytes(r, 32)
		}
		sig, err := sk.SignDeterministic(msg, nil)
		if err != nil {
			return err
		}
		expect, note := true, "valid"
		if *kind == "tamper" {
			expect = false
			switch i % 6 {
			case 0:
				sig, note = flipBit(sig, r, 0, ctLen), "c-tilde bit"
			case 1:
				sig, note = flipBit(sig, r, ctLen, ctLen+zLen), "z bit"
			case 2:
				sig, note = flipBit(sig, r, ctLen+zLen, len(sig)), "hint bit"
			case 3:
				msg, note = flipBit(msg, r, 0, len(msg)), "message bit"
			case 4:
				other, err := mldsa.NewPrivateKey(p, seedFor(*seed, "other", i))
				if err != nil {
					return err
				}
				if sig, err = other.SignDeterministic(msg, nil); err != nil {
					return err
				}
				note = "another key's signature"
			case 5:
				pk, note = flipBit(pk, r, 32, len(pk)), "pk t1 bit"
			}
		}
		if v := goVerify(p, pk, msg, sig); v != expect {
			return fmt.Errorf("case %d: Go verify %v, want %v (%s)", i, v, expect, note)
		}
		fmt.Fprintf(w, "%s-%04d\t%s\t%v\t%s\t%x\t%x\t%x\n", *seed, i, *alg, expect, note, pk, msg, sig)
	}
	fmt.Printf("%d cases (ML-DSA-%s, %s, seed %s) to %s\n", *n, *alg, *kind, *seed, *out)
	return w.Flush()
}

func bs(b []byte) data.PlutusData                        { return data.NewByteString(b) }
func in(n int64) data.PlutusData                         { return data.NewInteger(big.NewInt(n)) }
func con(t uint64, f ...data.PlutusData) data.PlutusData { return data.NewConstr(t, f...) }
func list(f ...data.PlutusData) data.PlutusData          { return data.NewList(f...) }

func dataConst(pd data.PlutusData) syn.Term[syn.DeBruijn] {
	return &syn.Constant{Con: &syn.Data{Inner: pd}}
}

func app(f syn.Term[syn.DeBruijn], a syn.Term[syn.DeBruijn]) syn.Term[syn.DeBruijn] {
	return &syn.Apply[syn.DeBruijn]{Function: f, Argument: a}
}

var bigBudget = cek.ExBudget{Mem: 1 << 50, Cpu: 1 << 60}

// describe gives a verdict and, for a bytestring or integer result, its value as text.
func describe(t syn.Term[syn.DeBruijn], err error) (string, string) {
	if err != nil {
		return "error", "-"
	}
	if c, ok := t.(*syn.Constant); ok {
		switch v := c.Con.(type) {
		case *syn.Bool:
			return strconv.FormatBool(v.Inner), "-"
		case syn.Bool:
			return strconv.FormatBool(v.Inner), "-"
		case *syn.Unit, syn.Unit:
			return "unit", "-"
		case *syn.ByteString:
			return "bytes", hex.EncodeToString(v.Inner)
		case syn.ByteString:
			return "bytes", hex.EncodeToString(v.Inner)
		case *syn.Integer:
			return "integer", v.Inner.String()
		case syn.Integer:
			return "integer", v.Inner.String()
		}
	}
	s := syn.PrettyTerm[syn.DeBruijn](t)
	if len(s) > 4000 {
		s = s[:4000]
	}
	return "other", strings.NewReplacer("\t", " ", "\n", " ").Replace(s)
}

func parseArg(a string) (syn.Term[syn.DeBruijn], data.PlutusData, error) {
	if len(a) < 2 || a[1] != ':' {
		return nil, nil, fmt.Errorf("bad argument %q", a)
	}
	v := a[2:]
	switch a[0] {
	case 'b':
		b, err := hex.DecodeString(v)
		if err != nil {
			return nil, nil, err
		}
		pd := bs(b)
		return dataConst(pd), pd, nil
	case 'd':
		b, err := hex.DecodeString(v)
		if err != nil {
			return nil, nil, err
		}
		pd, err := data.Decode(b)
		if err != nil {
			return nil, nil, err
		}
		return dataConst(pd), pd, nil
	case 'x':
		b, err := hex.DecodeString(v)
		if err != nil {
			return nil, nil, err
		}
		return &syn.Constant{Con: &syn.ByteString{Inner: b}}, nil, nil
	case 'i':
		n, ok := new(big.Int).SetString(v, 10)
		if !ok {
			return nil, nil, fmt.Errorf("bad integer %q", v)
		}
		return &syn.Constant{Con: &syn.Integer{Inner: n}}, nil, nil
	}
	return nil, nil, fmt.Errorf("bad argument kind %q", a[:1])
}

type job struct{ id, expect, args string }

type outcome struct {
	verdict, result      string
	cpu, mem             int64
	ledgerVerdict        string
	ledgerCpu, ledgerMem int64
	ms                   int64
	closedHex, errText   string
}

func loadCosts(path string, proto uint) (*cek.EvalContext, error) {
	cj, err := os.ReadFile(path)
	if err != nil {
		return nil, err
	}
	var costs []int64
	if err := json.Unmarshal(cj, &costs); err != nil {
		return nil, err
	}
	return lcommon.PooledEvalContext(lang.LanguageVersionV3, proto, costs)
}

func loadProgram(path string) (*syn.Program[syn.DeBruijn], []byte, []byte, error) {
	pb, err := readHex(path)
	if err != nil {
		return nil, nil, nil, err
	}
	prog, err := syn.DecodeDeBruijn(pb)
	if err != nil {
		return nil, nil, nil, err
	}
	_, cb, err := scriptHash(pb)
	return prog, pb, cb, err
}

func cmdBatch(args []string) error {
	fs := flag.NewFlagSet("batch", flag.ExitOnError)
	progFile := fs.String("program", "", "program flat hex")
	jobsFile := fs.String("jobs", "", "jobs TSV: id, expect, args")
	costsFile := fs.String("costs", "", "PlutusV3 cost model JSON list")
	proto := fs.Uint("proto", 12, "protocol major")
	closedOut := fs.String("closed-out", "", "closed programs (id, flat hex) for Scarab")
	out := fs.String("out", "", "results TSV")
	jobs := fs.Int("j", 4, "parallel evaluations")
	ledger := fs.Bool("ledger", false, "also Dingo's ledger path for one-Data-argument jobs")
	_ = fs.Parse(args)
	evalCtx, err := loadCosts(*costsFile, *proto)
	if err != nil {
		return err
	}
	prog, _, scriptCbor, err := loadProgram(*progFile)
	if err != nil {
		return err
	}
	f, err := os.Open(*jobsFile)
	if err != nil {
		return err
	}
	sc := bufio.NewScanner(f)
	sc.Buffer(make([]byte, 1<<20), 1<<26)
	var js []job
	first := true
	for sc.Scan() {
		if first {
			first = false
			continue
		}
		p := strings.Split(sc.Text(), "\t")
		if len(p) < 3 {
			return fmt.Errorf("bad job line")
		}
		js = append(js, job{p[0], p[1], p[2]})
	}
	f.Close()
	if err := sc.Err(); err != nil {
		return err
	}
	res := make([]outcome, len(js))
	var wg sync.WaitGroup
	next := make(chan int)
	for k := 0; k < *jobs; k++ {
		wg.Go(func() {
			for i := range next {
				res[i] = runJob(js[i], prog, scriptCbor, evalCtx, *ledger, *closedOut != "")
			}
		})
	}
	start := time.Now()
	for i := range js {
		next <- i
	}
	close(next)
	wg.Wait()
	fmt.Printf("%d jobs of %s on %s in %s\n", len(js), *jobsFile, *progFile, time.Since(start).Round(time.Millisecond))
	g, err := os.Create(*out)
	if err != nil {
		return err
	}
	defer g.Close()
	w := bufio.NewWriter(g)
	fmt.Fprintln(w, "id\texpect\tverdict\tcpu\tmem\tledger_verdict\tledger_cpu\tledger_mem\tms\tresult\terror")
	for i, r := range res {
		fmt.Fprintf(w, "%s\t%s\t%s\t%d\t%d\t%s\t%d\t%d\t%d\t%s\t%s\n", js[i].id, js[i].expect, r.verdict, r.cpu, r.mem,
			r.ledgerVerdict, r.ledgerCpu, r.ledgerMem, r.ms, r.result, r.errText)
	}
	if err := w.Flush(); err != nil {
		return err
	}
	if *closedOut != "" {
		h, err := os.Create(*closedOut)
		if err != nil {
			return err
		}
		defer h.Close()
		hw := bufio.NewWriter(h)
		for i, r := range res {
			fmt.Fprintf(hw, "%s\t%s\n", js[i].id, r.closedHex)
		}
		return hw.Flush()
	}
	return nil
}

func runJob(j job, prog *syn.Program[syn.DeBruijn], scriptCbor []byte, evalCtx *cek.EvalContext, ledger, closed bool) outcome {
	o := outcome{ledgerVerdict: "-", result: "-"}
	term := prog.Term
	var datas []data.PlutusData
	if j.args != "" && j.args != "-" {
		for _, a := range strings.Split(j.args, ",") {
			t, pd, err := parseArg(a)
			if err != nil {
				o.verdict, o.errText = "harness", err.Error()
				return o
			}
			term = app(term, t)
			datas = append(datas, pd)
		}
	}
	if closed {
		enc, err := syn.Encode(&syn.Program[syn.DeBruijn]{Version: prog.Version, Term: term})
		if err != nil {
			o.verdict, o.errText = "harness", err.Error()
			return o
		}
		o.closedHex = hex.EncodeToString(enc)
	}
	t0 := time.Now()
	m := cek.NewMachine[syn.DeBruijn](lang.LanguageVersionV3, 0, evalCtx)
	m.SetProgramVersion(prog.Version)
	m.ExBudget = bigBudget
	r, runErr := m.Run(term)
	used := bigBudget.Sub(&m.ExBudget)
	o.ms = time.Since(t0).Milliseconds()
	o.verdict, o.result = describe(r, runErr)
	o.cpu, o.mem = used.Cpu, used.Mem
	if runErr != nil {
		o.errText = strings.NewReplacer("\t", " ", "\n", " ").Replace(runErr.Error())
		if len(o.errText) > 200 {
			o.errText = o.errText[:200]
		}
	}
	if ledger && len(datas) == 1 && datas[0] != nil {
		u, _, lerr := lcommon.PlutusV3Script(scriptCbor).EvaluateContextWithLogs(context.Background(), datas[0],
			lcommon.ExUnits{Memory: bigBudget.Mem, Steps: bigBudget.Cpu}, evalCtx)
		o.ledgerCpu, o.ledgerMem = u.Steps, u.Memory
		if lerr != nil {
			o.ledgerVerdict = "error"
		} else {
			o.ledgerVerdict = "unit"
		}
	}
	return o
}

func cmdEncode(args []string) error {
	fs := flag.NewFlagSet("encode", flag.ExitOnError)
	inFile := fs.String("in", "", "textual UPLC")
	out := fs.String("out", "", "flat hex out")
	_ = fs.Parse(args)
	src, err := os.ReadFile(*inFile)
	if err != nil {
		return err
	}
	p, err := syn.Parse(string(src))
	if err != nil {
		return err
	}
	d, err := syn.NameToDeBruijn(p)
	if err != nil {
		return err
	}
	enc, err := syn.Encode(d)
	if err != nil {
		return err
	}
	h, cb, err := scriptHash(enc)
	if err != nil {
		return err
	}
	fmt.Printf("%s: %d B flat, %d B as a witness, V3 hash %x\n", *out, len(enc), len(cb), h)
	return os.WriteFile(*out, []byte(hex.EncodeToString(enc)+"\n"), 0o644)
}

func cmdApply(args []string) error {
	fs := flag.NewFlagSet("apply", flag.ExitOnError)
	ff := fs.String("f", "", "function program flat hex")
	af := fs.String("a", "", "argument program flat hex")
	out := fs.String("out", "", "result flat hex")
	_ = fs.Parse(args)
	fp, _, _, err := loadProgram(*ff)
	if err != nil {
		return err
	}
	ap, _, _, err := loadProgram(*af)
	if err != nil {
		return err
	}
	p := &syn.Program[syn.DeBruijn]{Version: fp.Version, Term: app(fp.Term, ap.Term)}
	enc, err := syn.Encode(p)
	if err != nil {
		return err
	}
	h, cb, err := scriptHash(enc)
	if err != nil {
		return err
	}
	fmt.Printf("%s: %d B flat, %d B as a witness, V3 hash %x\n", *out, len(enc), len(cb), h)
	return os.WriteFile(*out, []byte(hex.EncodeToString(enc)+"\n"), 0o644)
}

func cmdInfo(args []string) error {
	fs := flag.NewFlagSet("info", flag.ExitOnError)
	pf := fs.String("program", "", "program flat hex")
	_ = fs.Parse(args)
	_, pb, cb, err := loadProgram(*pf)
	if err != nil {
		return err
	}
	h, _, _ := scriptHash(pb)
	fmt.Printf("%s: %d B flat, %d B as a witness, V3 hash %x\n", *pf, len(pb), len(cb), h)
	return nil
}
