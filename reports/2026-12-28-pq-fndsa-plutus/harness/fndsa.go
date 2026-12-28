package main

// FN-DSA-512 keys, signatures and verdicts from go-fn-dsa v0.3.0, the library gouroboros (and so Dingo 14accd2)
// verifies FN-DSA-512 witnesses with: kes/leaf.go Verify calls fndsa.Verify(vk, fndsa.DOMAIN_NONE, 0, msg, sig).
//
//	fndsa keygen -seed S -n N -out KEYS.tsv           id, sk, vk (sk stays in a private directory)
//	fndsa sign -keys KEYS.tsv -in REQ.tsv -seed S -out SIGS.tsv
//	    REQ.tsv: id, key, iface, pfx, msg (hex). iface full: pure, empty context; ctx: pfx is the context;
//	    pre: pfx is the context, msg the SHA3-256 of the message.
//	fndsa verify -in CASES.tsv -out V.tsv            CASES.tsv: the columns id, iface, pk, pfx, msg, sig (hex),
//	    and ref or expect (the expected verdict), found by name, as in cases/main.tsv.
//	    iface mu: msg is the 64-byte message representative (Verify with id 0xFFFFFFFF).
//	fndsa kat -out KAT.tsv                           go-fn-dsa's own known-answer vectors for n = 512: the ten of
//	    fndsa_test.go, regenerated and checked against its digests, and the one of vrfy_test.go.
//	fndsa vaultctx -keys KEYS.tsv -seed S -n N -vault V.flat.hex [-variants a,b] -out JOBS.tsv
//	    Plutus V3 spending contexts for the vault (the example wrapper: inline datum B pk, redeemer B sig over
//	    blake2b_256(serialiseData(List [ownRef, List outputs]))), as batch jobs, for the first N keys. Variants:
//	    good, good-2out (two outputs), sig-flip (one signature bit), outputs-changed (outputs other than the signed
//	    ones), replay (another ownRef), pk-flip (one datum key bit, the owner's signature), other-key (the next
//	    key's signature over the same message).

import (
	"bufio"
	"bytes"
	"crypto"
	"encoding/hex"
	"flag"
	"fmt"
	"os"
	"strings"

	"github.com/pornin/go-fn-dsa/fndsa"
	"golang.org/x/crypto/sha3"
)

func shakeReader(parts ...string) *bytes.Reader {
	h := sha3.NewShake256()
	for _, p := range parts {
		h.Write([]byte(p))
		h.Write([]byte{0})
	}
	buf := make([]byte, 4096)
	h.Read(buf)
	return bytes.NewReader(buf)
}

func readTSV(path string) ([][]string, error) {
	_, rows, err := readTSVHead(path)
	return rows, err
}

// readTSVHead: the header's column names, and the rows after it.
func readTSVHead(path string) ([]string, [][]string, error) {
	f, err := os.Open(path)
	if err != nil {
		return nil, nil, err
	}
	defer f.Close()
	sc := bufio.NewScanner(f)
	sc.Buffer(make([]byte, 1<<20), 1<<26)
	var head []string
	var rows [][]string
	for sc.Scan() {
		if head == nil {
			head = strings.Split(sc.Text(), "\t")
			continue
		}
		if sc.Text() == "" {
			continue
		}
		rows = append(rows, strings.Split(sc.Text(), "\t"))
	}
	return head, rows, sc.Err()
}

func unhex(s string) []byte {
	b, err := hex.DecodeString(s)
	if err != nil {
		panic(err)
	}
	return b
}

// goFnDsa is go-fn-dsa's verdict; a panic of the library is reported as such, never as a verdict.
func goFnDsa(iface string, pk, pfx, msg, sig []byte) (verdict string) {
	defer func() {
		if recover() != nil {
			verdict = "panic"
		}
	}()
	var ok bool
	switch iface {
	case "full":
		ok = fndsa.Verify(pk, fndsa.DOMAIN_NONE, 0, msg, sig)
	case "ctx":
		ok = fndsa.Verify(pk, fndsa.DomainContext(pfx), 0, msg, sig)
	case "pre":
		ok = fndsa.Verify(pk, fndsa.DomainContext(pfx), crypto.SHA3_256, msg, sig)
	case "mu":
		ok = fndsa.Verify(pk, nil, crypto.Hash(0xFFFFFFFF), msg, sig)
	default:
		return "bad-iface"
	}
	if ok {
		return "true"
	}
	return "false"
}

func cmdFnDsa(args []string) error {
	if len(args) < 1 {
		return fmt.Errorf("fndsa keygen|sign|verify|kat")
	}
	fs := flag.NewFlagSet("fndsa", flag.ExitOnError)
	seed := fs.String("seed", "", "seed string")
	n := fs.Int("n", 1, "count")
	in := fs.String("in", "", "input TSV")
	keys := fs.String("keys", "", "keys TSV")
	out := fs.String("out", "", "output TSV")
	vault := fs.String("vault", "", "vault flat hex (its hash is the vault address)")
	variants := fs.String("variants", "", "comma-separated vault variants (default: all)")
	_ = fs.Parse(args[1:])
	g, err := os.Create(*out)
	if err != nil {
		return err
	}
	defer g.Close()
	w := bufio.NewWriter(g)
	defer w.Flush()
	switch args[0] {
	case "keygen":
		if *seed == "" {
			return fmt.Errorf("-seed is required")
		}
		fmt.Fprintln(w, "id\tsk\tvk")
		for i := 0; i < *n; i++ {
			sk, vk, err := fndsa.KeyGen(9, shakeReader("fndsa-plutus", "keygen", *seed, fmt.Sprint(i)))
			if err != nil {
				return err
			}
			fmt.Fprintf(w, "k%d\t%x\t%x\n", i, sk, vk)
		}
	case "sign":
		if *seed == "" {
			return fmt.Errorf("-seed is required")
		}
		krows, err := readTSV(*keys)
		if err != nil {
			return err
		}
		sks := map[string][]byte{}
		vks := map[string][]byte{}
		for _, r := range krows {
			sks[r[0]], vks[r[0]] = unhex(r[1]), unhex(r[2])
		}
		rows, err := readTSV(*in)
		if err != nil {
			return err
		}
		fmt.Fprintln(w, "id\tkey\tiface\tpk\tpfx\tmsg\tsig")
		for _, r := range rows {
			id, key, iface, pfx, msg := r[0], r[1], r[2], unhex(r[3]), unhex(r[4])
			rng := shakeReader("fndsa-plutus", "sign", *seed, id)
			var sig []byte
			switch iface {
			case "full":
				sig, err = fndsa.Sign(rng, sks[key], fndsa.DOMAIN_NONE, 0, msg)
			case "ctx":
				sig, err = fndsa.Sign(rng, sks[key], fndsa.DomainContext(pfx), 0, msg)
			case "pre":
				sig, err = fndsa.Sign(rng, sks[key], fndsa.DomainContext(pfx), crypto.SHA3_256, msg)
			default:
				err = fmt.Errorf("bad iface %q", iface)
			}
			if err != nil {
				return err
			}
			fmt.Fprintf(w, "%s\t%s\t%s\t%x\t%x\t%x\t%x\n", id, key, iface, vks[key], pfx, msg, sig)
		}
	case "verify":
		head, rows, err := readTSVHead(*in)
		if err != nil {
			return err
		}
		col := map[string]int{}
		for i, h := range head {
			col[h] = i
		}
		for _, name := range []string{"id", "iface", "pk", "pfx", "msg", "sig"} {
			if _, ok := col[name]; !ok {
				return fmt.Errorf("%s: no column %q", *in, name)
			}
		}
		exp, ok := col["ref"]
		if !ok {
			if exp, ok = col["expect"]; !ok {
				return fmt.Errorf("%s: no column ref or expect", *in)
			}
		}
		fmt.Fprintln(w, "id\texpect\tgo")
		for _, r := range rows {
			v := goFnDsa(r[col["iface"]], unhex(r[col["pk"]]), unhex(r[col["pfx"]]), unhex(r[col["msg"]]), unhex(r[col["sig"]]))
			fmt.Fprintf(w, "%s\t%s\t%s\n", r[col["id"]], r[exp], v)
		}
	case "kat":
		// fndsa_test.go testFNDSA_KAT_inner for logn = 9: each of the ten vectors is regenerated from its seed and
		// checked against the SHA3-256 digest of sk || vk || sig in kat_512; then vrfy_test.go TestVerify512's vector.
		fmt.Fprintln(w, "id\texpect\tiface\tpk\tpfx\tmsg\tsig")
		for j := 0; j < 10; j++ {
			sd := []byte{9, byte(j), byte(j >> 8), byte(j >> 16), byte(j >> 24)}
			var kg [32]byte
			var sgn [40]byte
			sh := sha3.NewShake256()
			sh.Write(sd)
			sh.Read(kg[:])
			sh.Read(sgn[:])
			sk, vk, err := fndsa.KeyGen(9, bytes.NewReader(kg[:]))
			if err != nil {
				return err
			}
			ctx := []byte("domain")
			msg := []byte("message")
			iface := "ctx"
			var id crypto.Hash
			if j&1 == 1 {
				iface, id = "pre", crypto.SHA3_256
				hv := sha3.Sum256(msg)
				msg = hv[:]
			}
			sig, err := fndsa.Sign(bytes.NewReader(sgn[:]), sk, fndsa.DomainContext(ctx), id, msg)
			if err != nil {
				return err
			}
			sc := sha3.New256()
			sc.Write(sk)
			sc.Write(vk)
			sc.Write(sig)
			got := fmt.Sprintf("%x", sc.Sum(nil))
			if got != kat512[j] {
				return fmt.Errorf("KAT_512[%d]: hash %s, expected %s", j, got, kat512[j])
			}
			fmt.Fprintf(w, "kat512.%d\ttrue\t%s\t%x\t%x\t%x\t%x\n", j, iface, vk, ctx, msg, sig)
		}
		vk, sig := unhex(katVerify512Vk), unhex(katVerify512Sig)
		fmt.Fprintf(w, "katverify512\ttrue\tctx\t%x\t%x\t%x\t%x\n", vk, []byte("context"), []byte("message"), sig)
	case "vaultctx":
		return vaultCtx(w, *keys, *seed, *n, *vault, *variants)
	default:
		return fmt.Errorf("unknown fndsa command %q", args[0])
	}
	return nil
}
