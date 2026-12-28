// ctx: Plutus V3 ScriptContexts for the split guard's two validators, as batch jobs (one d: argument each).
//
//	mldsasplit ctx -mode reg|vault -alg 44 -seed S -n N -d D.tsv -policy POLICY.flat.hex -out JOBS.tsv
//	    D.tsv: a batch output of reg-core on the keys of seed S (id, ..., result = D hex in column 10).
//	    [-forged F.tsv]: id, D' hex, msg hex, sig hex: a forged matrix and a signature valid under it (vault/reg
//	    variants "forged-*").
//
// reg variants (minting context, redeemer B pk, script info MintingScript P):
//
//	good (mint {P: {H(D): 1}}), burn ({P: {H(D): -1}}, redeemer B ""), name-flip (H(D) with one bit changed),
//	name-otherkey (H(D) of the next key), qty2 (quantity 2), two-names (H(D) and H(D'): 1 each),
//	pk-otherkey (redeemer the next key's pk, name H(D)), forged-name (name H(D'), D' the forged matrix's datum)
//
// vault variants (spending context, inline datum B n, reference input holding P's token n with inline datum B D):
//
//	good, sig-flip, outputs-changed, replay (another ownRef), d-flip (the certificate output's datum with one bit of K
//	changed, genuine token), other-policy (token n of another policy), no-cert (no reference input), cert-second
//	(an unrelated reference input first), forged-genuine-token (D', token n=H(D)), forged-fake-policy (D', a token
//	H(D') of another policy), forged-unregistered (D', a token H(D') of P: a certificate P refuses to mint, see reg
//	forged-name)
package main

import (
	"bufio"
	"crypto/mldsa"
	"crypto/sha256"
	"encoding/hex"
	"flag"
	"fmt"
	"math/rand/v2"
	"os"
	"strings"

	"github.com/blinklabs-io/plutigo/data"
)

func emptyMap() data.PlutusData { return data.NewMap(nil) }

func value(lovelace int64, assets ...[3]any) data.PlutusData {
	pairs := [][2]data.PlutusData{{bs(nil), data.NewMap([][2]data.PlutusData{{bs(nil), in(lovelace)}})}}
	for _, a := range assets {
		pairs = append(pairs, [2]data.PlutusData{bs(a[0].([]byte)), data.NewMap([][2]data.PlutusData{{bs(a[1].([]byte)), in(a[2].(int64))}})})
	}
	return data.NewMap(pairs)
}

func keyAddr(h []byte) data.PlutusData    { return con(0, con(0, bs(h)), con(1)) }
func scriptAddr(h []byte) data.PlutusData { return con(0, con(1, bs(h)), con(1)) }
func txOut(addr, val, datum data.PlutusData) data.PlutusData {
	return con(0, addr, val, datum, con(1))
}
func inline(d data.PlutusData) data.PlutusData { return con(2, d) }
func outRef(id []byte, ix int64) data.PlutusData {
	return con(0, bs(id), in(ix))
}
func txInInfo(ref, out data.PlutusData) data.PlutusData { return con(0, ref, out) }

var always = con(0, con(0, con(0), con(1)), con(0, con(2), con(1)))

func txInfo(inputs, refs, outputs []data.PlutusData, mint data.PlutusData, redeemers [][2]data.PlutusData, txID []byte) data.PlutusData {
	return con(0,
		list(inputs...), list(refs...), list(outputs...), in(400_000), mint, list(), emptyMap(), always, list(),
		data.NewMap(redeemers), emptyMap(), bs(txID), emptyMap(), list(), con(1), con(1))
}

func readD(path string) (map[string][]byte, error) {
	f, err := os.Open(path)
	if err != nil {
		return nil, err
	}
	defer f.Close()
	sc := bufio.NewScanner(f)
	sc.Buffer(make([]byte, 1<<20), 1<<26)
	out := map[string][]byte{}
	first := true
	for sc.Scan() {
		if first {
			first = false
			continue
		}
		p := strings.Split(sc.Text(), "\t")
		if len(p) < 10 || p[2] != "bytes" {
			continue
		}
		b, err := hex.DecodeString(p[9])
		if err != nil {
			return nil, err
		}
		out[p[0]] = b
	}
	return out, sc.Err()
}

type forged struct{ d, msg, sig []byte }

func readForged(path string) (map[string]forged, error) {
	out := map[string]forged{}
	if path == "" {
		return out, nil
	}
	b, err := os.ReadFile(path)
	if err != nil {
		return nil, err
	}
	for i, line := range strings.Split(string(b), "\n") {
		if i == 0 || line == "" {
			continue
		}
		p := strings.Split(line, "\t")
		if len(p) != 4 {
			return nil, fmt.Errorf("%s line %d: %d fields", path, i+1, len(p))
		}
		var f forged
		if f.d, err = hex.DecodeString(p[1]); err != nil {
			return nil, err
		}
		if f.msg, err = hex.DecodeString(p[2]); err != nil {
			return nil, err
		}
		if f.sig, err = hex.DecodeString(p[3]); err != nil {
			return nil, err
		}
		out[p[0]] = f
	}
	return out, nil
}

func cmdCtx(args []string) error {
	fs := flag.NewFlagSet("ctx", flag.ExitOnError)
	mode := fs.String("mode", "vault", "reg or vault")
	alg := fs.String("alg", "44", "44 or 65")
	seed := fs.String("seed", "", "the key seed of gen")
	n := fs.Int("n", 10, "keys")
	dFile := fs.String("d", "", "reg-core batch output on the keys")
	policyFile := fs.String("policy", "", "registration policy flat hex (its hash is P)")
	vaultFile := fs.String("vault", "", "vault flat hex (its hash is the vault address)")
	forgedFile := fs.String("forged", "", "forged matrices and signatures")
	variants := fs.String("variants", "", "comma-separated variants (default: all of the mode)")
	out := fs.String("out", "", "jobs TSV")
	_ = fs.Parse(args)
	p, err := params(*alg)
	if err != nil {
		return err
	}
	ds, err := readD(*dFile)
	if err != nil {
		return err
	}
	fg, err := readForged(*forgedFile)
	if err != nil {
		return err
	}
	_, pb, _, err := loadProgram(*policyFile)
	if err != nil {
		return err
	}
	pid, _, _ := scriptHash(pb)
	vh := make([]byte, 28)
	if *vaultFile != "" {
		_, vb, _, err := loadProgram(*vaultFile)
		if err != nil {
			return err
		}
		vh, _, _ = scriptHash(vb)
	}
	otherPolicy := blake2b224([]byte("another policy"))
	all := map[string][]string{
		"reg": {"good", "burn", "name-flip", "name-otherkey", "qty2", "two-names", "pk-otherkey", "forged-name"},
		"vault": {"good", "sig-flip", "outputs-changed", "replay", "d-flip", "other-policy", "no-cert", "cert-second",
			"forged-genuine-token", "forged-fake-policy", "forged-unregistered"},
	}[*mode]
	if *variants != "" {
		all = strings.Split(*variants, ",")
	}
	f, err := os.Create(*out)
	if err != nil {
		return err
	}
	defer f.Close()
	w := bufio.NewWriter(f)
	fmt.Fprintln(w, "id\texpect\targs")
	for i := 0; i < *n; i++ {
		id := fmt.Sprintf("%s-%04d", *seed, i)
		D, ok := ds[id]
		if !ok {
			return fmt.Errorf("no D for %s", id)
		}
		sk, err := mldsa.NewPrivateKey(p, seedFor(*seed, "key", i))
		if err != nil {
			return err
		}
		pk := sk.PublicKey().Bytes()
		name := blake2b256(D)
		nextID := fmt.Sprintf("%s-%04d", *seed, (i+1)%*n)
		nextD := ds[nextID]
		fgd, haveForged := fg[id]
		for _, v := range all {
			if strings.HasPrefix(v, "forged") && !haveForged {
				continue
			}
			// one stream per (key, variant), so that a second pass (with the forger's signatures) builds the
			// same transactions
			rs := sha256.Sum256([]byte("mldsa-split|ctx|" + *seed + "|" + *mode + "|" + id + "|" + v))
			r := rand.New(rand.NewChaCha8(rs))
			var ctx data.PlutusData
			expect := "error"
			switch *mode {
			case "reg":
				nm, qty, red := name, int64(1), bs(pk)
				var extra [][2]data.PlutusData
				switch v {
				case "good":
					expect = "unit"
				case "burn":
					expect, qty, red = "unit", -1, bs(nil)
				case "name-flip":
					nm = append([]byte(nil), name...)
					nm[r.IntN(32)] ^= 1 << r.UintN(8)
				case "name-otherkey":
					nm = blake2b256(nextD)
				case "qty2":
					qty = 2
				case "two-names":
					o := append([]byte(nil), D...)
					o[len(o)-1] ^= 1
					extra = [][2]data.PlutusData{{bs(blake2b256(o)), in(1)}}
				case "pk-otherkey":
					red = bs(nextD[64 : 64+len(pk)])
				case "forged-name":
					nm = blake2b256(fgd.d)
				}
				toks := [][2]data.PlutusData{{bs(nm), in(qty)}}
				toks = append(toks, extra...)
				mint := data.NewMap([][2]data.PlutusData{{bs(pid), data.NewMap(toks)}})
				fee := randBytes(r, 32)
				inRef := outRef(randBytes(r, 32), 0)
				payer := keyAddr(randBytes(r, 28))
				ins := []data.PlutusData{txInInfo(inRef, txOut(payer, value(50_000_000), con(0)))}
				outs := []data.PlutusData{txOut(payer, value(100_000_000, [3]any{pid, nm, qty}), inline(bs(D)))}
				reds := [][2]data.PlutusData{{con(0, bs(pid)), red}}
				ti := txInfo(ins, nil, outs, mint, reds, fee)
				ctx = con(0, ti, red, con(0, bs(pid)))
			case "vault":
				own := outRef(randBytes(r, 32), int64(r.IntN(4)))
				locked := 2_000_000 + int64(r.IntN(9_998_000_000))
				payee := txOut(keyAddr(randBytes(r, 28)), value(locked-1_000_000), con(0))
				outputs := []data.PlutusData{payee}
				vaultDatumD := bs(name)
				certD, certPolicy, certName := D, pid, name
				refs := 1
				msgOutputs := outputs
				signOwn := own
				var sig []byte
				switch v {
				case "good":
					expect = "unit"
				case "outputs-changed":
					outputs = []data.PlutusData{txOut(keyAddr(randBytes(r, 28)), value(locked-1_000_000), con(0))}
				case "replay":
					own = outRef(randBytes(r, 32), 0)
				case "d-flip":
					certD = append([]byte(nil), D...)
					k := 64 + len(pk) + r.IntN(len(D)-64-len(pk))
					certD[k] ^= 1 << r.UintN(8)
				case "other-policy":
					certPolicy = otherPolicy
				case "no-cert":
					refs = 0
				case "cert-second":
					expect = "unit"
					refs = 2
				case "forged-genuine-token":
					certD = fgd.d
				case "forged-fake-policy":
					certD, certPolicy, certName, vaultDatumD = fgd.d, otherPolicy, blake2b256(fgd.d), bs(blake2b256(fgd.d))
				case "forged-unregistered":
					certD, certName, vaultDatumD = fgd.d, blake2b256(fgd.d), bs(blake2b256(fgd.d))
					expect = "unit" // only if P had minted H(D'): the reg variant forged-name shows it refuses
				}
				msgData, err := data.Encode(list(signOwn, list(msgOutputs...)))
				if err != nil {
					return err
				}
				msg := blake2b256(msgData)
				if strings.HasPrefix(v, "forged") {
					// the forger's signature over this transaction's message, under its matrix (python src/forge.py)
					sig = nil
					if fs, ok := fg[id+"|"+hex.EncodeToString(msg)]; ok {
						sig = fs.sig
					}
					if sig == nil {
						fmt.Fprintf(w, "%s|%s|need\t%s\t-\n", id, v, hex.EncodeToString(msg))
						continue
					}
				} else if sig, err = sk.SignDeterministic(msg, nil); err != nil {
					return err
				}
				if v == "sig-flip" {
					sig = append([]byte(nil), sig...)
					sig[r.IntN(len(sig))] ^= 1 << r.UintN(8)
				}
				vaultOut := txOut(scriptAddr(vh), value(locked), inline(vaultDatumD))
				ins := []data.PlutusData{txInInfo(own, vaultOut)}
				var refIns []data.PlutusData
				if refs == 2 {
					refIns = append(refIns, txInInfo(outRef(randBytes(r, 32), 1), txOut(keyAddr(randBytes(r, 28)), value(5_000_000), con(0))))
				}
				if refs >= 1 {
					certOut := txOut(keyAddr(randBytes(r, 28)), value(80_000_000, [3]any{certPolicy, certName, int64(1)}), inline(bs(certD)))
					refIns = append(refIns, txInInfo(outRef(randBytes(r, 32), 0), certOut))
				}
				reds := [][2]data.PlutusData{{con(1, own), bs(sig)}}
				ti := txInfo(ins, refIns, outputs, emptyMap(), reds, randBytes(r, 32))
				ctx = con(0, ti, bs(sig), con(1, own, con(0, vaultDatumD)))
			}
			enc, err := data.Encode(ctx)
			if err != nil {
				return err
			}
			fmt.Fprintf(w, "%s|%s\t%s\td:%s\n", id, v, expect, hex.EncodeToString(enc))
		}
	}
	fmt.Printf("%s contexts for %d keys of %s, policy %x, vault %x, to %s\n", *mode, *n, *seed, pid, vh, *out)
	return w.Flush()
}
