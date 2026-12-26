// mldsasplit vectors -alg 44|65 -acvp ACVP.json [-official OFFICIAL.json] -out CASES.tsv (from the 2026-12-24
// prototype's vectors.go): a NIST ACVP ML-DSA sigVer file (the parameter set's groups only) (tg1 external/pure, tg2 external/preHash, tg8 internal; tg7 gives μ, not a message, and is
// left out) and its official.json (acvp2, acvp6, cip0206.v0-v2) as cases. The expected verdict of every case is
// Go crypto/mldsa's Verify in pure mode with an empty context, the function the guard implements. For tg1 the oracle
// is first checked against ACVP's own testPassed with the case's context.
package main

import (
	"crypto/mldsa"
	"encoding/hex"
	"encoding/json"
	"flag"
	"fmt"
	"os"
	"strings"
)

type acvpFile struct {
	TestGroups []struct {
		TgID      int    `json:"tgId"`
		Interface string `json:"signatureInterface"`
		PreHash   string `json:"preHash"`
		ExtMu     bool   `json:"externalMu"`
		ParamSet  string `json:"parameterSet"`
		Tests     []struct {
			TcID       int    `json:"tcId"`
			TestPassed bool   `json:"testPassed"`
			PK         string `json:"pk"`
			Message    string `json:"message"`
			Context    string `json:"context"`
			Signature  string `json:"signature"`
			Reason     string `json:"reason"`
		} `json:"tests"`
	} `json:"testGroups"`
}

type officialFile struct {
	Vectors []struct {
		Name  string `json:"name"`
		PK    string `json:"pk"`
		Msg   string `json:"msg"`
		Sig   string `json:"sig"`
		Valid bool   `json:"valid"`
	} `json:"vectors"`
}

type testCase struct {
	ID, Note string
	PK, Msg  []byte
	Sig      []byte
	Expect   bool
}

func verifyCtx(par mldsa.Parameters, pk, msg, sig []byte, ctx []byte) bool {
	p, err := mldsa.NewPublicKey(par, pk)
	if err != nil {
		return false
	}
	return mldsa.Verify(p, msg, sig, &mldsa.Options{Context: string(ctx)}) == nil
}

func cmdVectors(args []string) error {
	fs := flag.NewFlagSet("vectors", flag.ExitOnError)
	alg := fs.String("alg", "44", "44 or 65")
	acvp := fs.String("acvp", "", "ACVP sigVer JSON")
	off := fs.String("official", "", "official.json")
	out := fs.String("out", "", "cases TSV")
	_ = fs.Parse(args)
	par, err := params(*alg)
	if err != nil {
		return err
	}
	valid := func(pk, msg, sig []byte) bool { return goVerify(par, pk, msg, sig) }
	var cases []testCase
	dh := func(s string) []byte { b, _ := hex.DecodeString(strings.TrimSpace(s)); return b }
	if *off != "" {
		ob, err := os.ReadFile(*off)
		if err != nil {
			return err
		}
		var o officialFile
		if err := json.Unmarshal(ob, &o); err != nil {
			return err
		}
		for _, v := range o.Vectors {
			pk, msg, sig := dh(v.PK), dh(v.Msg), dh(v.Sig)
			if got := valid(pk, msg, sig); got != v.Valid {
				return fmt.Errorf("official %s: Go %v, file %v", v.Name, got, v.Valid)
			}
			cases = append(cases, testCase{ID: "official-" + v.Name, PK: pk, Msg: msg, Sig: sig, Expect: v.Valid, Note: "official.json " + v.Name})
		}
	}
	ab, err := os.ReadFile(*acvp)
	if err != nil {
		return err
	}
	var a acvpFile
	if err := json.Unmarshal(ab, &a); err != nil {
		return err
	}
	checked := 0
	for _, g := range a.TestGroups {
		if g.ExtMu || g.ParamSet != "ML-DSA-"+*alg {
			continue
		}
		for _, t := range g.Tests {
			pk, msg, ctx, sig := dh(t.PK), dh(t.Message), dh(t.Context), dh(t.Signature)
			if g.Interface == "external" && g.PreHash == "pure" {
				if got := verifyCtx(par, pk, msg, sig, ctx); got != t.TestPassed {
					return fmt.Errorf("acvp tc %d: Go with its context %v, testPassed %v", t.TcID, got, t.TestPassed)
				}
				checked++
			}
			exp := valid(pk, msg, sig)
			note := fmt.Sprintf("acvp tg%d %s/%s ctx %dB testPassed %v: %s", g.TgID, g.Interface, g.PreHash, len(ctx), t.TestPassed, t.Reason)
			cases = append(cases, testCase{ID: fmt.Sprintf("acvp-tc%03d", t.TcID), PK: pk, Msg: msg, Sig: sig, Expect: exp, Note: note})
		}
	}
	f, err := os.Create(*out)
	if err != nil {
		return err
	}
	defer f.Close()
	fmt.Fprintln(f, "id\talg\texpect\tnote\tpk\tmsg\tsig")
	for _, c := range cases {
		fmt.Fprintf(f, "%s\t%s\t%v\t%s\t%x\t%x\t%x\n", c.ID, *alg, c.Expect, c.Note, c.PK, c.Msg, c.Sig)
	}
	fmt.Printf("%d cases to %s (oracle checked against testPassed with the context on %d tg1 cases)\n", len(cases), *out, checked)
	return nil
}
