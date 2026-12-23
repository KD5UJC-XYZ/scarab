// SPDX-License-Identifier: Apache-2.0

// Command generator writes the vectors of Sum6KES over an ML-DSA-44 leaf, in
// the two schemes a post-quantum genesis of Dingo selects with pqCrypto.kes
// "sum6-ml-dsa-44" and "hashed-compact-sum6-ml-dsa-44", as gouroboros computes
// them (kes.Sum6MLDSA44 and kes.HashedCompactSum6MLDSA44, KESSignObject,
// KESVerifyObject), and the key files bursa writes of those keys.
//
//	generator gen > ../vectors.json
//	generator verify scarab.json
//
// gen writes, for two public seeds, the root key, the SHA-256 of the secret
// key data, of the signature object and of the key file's CBOR at every
// period, the whole signature objects at five periods, and altered signatures
// with gouroboros's verdict on each. verify reads keys, key files and
// signatures another implementation made and checks them with gouroboros and
// bursa; it exits 1 if one differs.
package main

import (
	"bytes"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"os"

	"github.com/blinklabs-io/bursa"
	"github.com/blinklabs-io/gouroboros/kes"
	"github.com/blinklabs-io/gouroboros/pqcrypto"
)

type scheme struct {
	genesis string
	alg     pqcrypto.AlgID
	sum     kes.SumScheme
	other   pqcrypto.AlgID
	fnDsa   pqcrypto.AlgID
}

var schemes = []scheme{
	{
		"sum6-ml-dsa-44", pqcrypto.AlgSum6KESMLDSA44, kes.Sum6MLDSA44,
		pqcrypto.AlgHashedCompactSum6KESMLDSA44, pqcrypto.AlgSum6KESFNDSA512,
	},
	{
		"hashed-compact-sum6-ml-dsa-44", pqcrypto.AlgHashedCompactSum6KESMLDSA44,
		kes.HashedCompactSum6MLDSA44, pqcrypto.AlgSum6KESMLDSA44,
		pqcrypto.AlgHashedCompactSum6KESFNDSA512,
	},
}

var (
	message      = []byte("cardano block header body under a post quantum KES leaf")
	otherMessage = []byte("cardano block header body under a post quantum KES leag")
	fullPeriods  = []uint64{0, 1, 31, 32, 63}
)

func seeds() [][]byte {
	counting := make([]byte, 32)
	for i := range counting {
		counting[i] = byte(i)
	}
	return [][]byte{counting, bytes.Repeat([]byte{0x2a}, 32)}
}

type period struct {
	Period          uint64 `json:"period"`
	DataSHA256      string `json:"data_sha256"`
	SignatureSHA256 string `json:"signature_sha256"`
	KeyFileSHA256   string `json:"key_file_cbor_sha256"`
}

type signature struct {
	Period uint64 `json:"period"`
	Object string `json:"object"`
}

type key struct {
	Seed       string      `json:"seed"`
	Root       string      `json:"root"`
	Periods    []period    `json:"periods"`
	Signatures []signature `json:"signatures"`
}

type edit struct {
	Kind   string `json:"kind"`
	Offset int    `json:"offset"`
	Value  int    `json:"value"`
}

type tampered struct {
	Description     string `json:"description"`
	SignaturePeriod uint64 `json:"signature_period"`
	VerifyPeriod    uint64 `json:"verify_period"`
	RootOfKey       int    `json:"root_of_key"`
	Message         string `json:"message"`
	Edit            edit   `json:"edit"`
	Verdict         string `json:"verdict"`
}

type schemeVectors struct {
	Genesis             string     `json:"genesis"`
	Algorithm           int        `json:"algorithm"`
	VerificationKeySize int        `json:"verification_key_size"`
	SignatureSize       int        `json:"signature_size"`
	SecretKeySize       int        `json:"secret_key_size"`
	Keys                []key      `json:"keys"`
	Tampered            []tampered `json:"tampered"`
}

type vectors struct {
	Gouroboros         string          `json:"gouroboros"`
	Bursa              string          `json:"bursa"`
	Go                 string          `json:"go"`
	Message            string          `json:"message"`
	OtherMessage       string          `json:"other_message"`
	KeyFileType        string          `json:"key_file_type"`
	KeyFileDescription string          `json:"key_file_description"`
	Schemes            []schemeVectors `json:"schemes"`
}

func digest(b []byte) string {
	d := sha256.Sum256(b)
	return hex.EncodeToString(d[:])
}

func must[A any](a A, err error) A {
	if err != nil {
		fmt.Fprintln(os.Stderr, err)
		os.Exit(2)
	}
	return a
}

func keyFileCbor(sk *kes.SumSecretKey) (bursa.KeyFile, []byte) {
	kf := must(bursa.PQKESSigningKeyFile(sk))
	return kf, must(hex.DecodeString(kf.CborHex))
}

// walk calls each with the key of every period, from period 0.
func walk(s kes.SumScheme, seed []byte, each func(*kes.SumSecretKey)) []byte {
	sk, root, err := s.KeyGen(seed)
	must(0, err)
	for {
		each(sk)
		if sk.Period+1 == s.MaxPeriod() {
			return root
		}
		sk = must(s.Update(sk))
	}
}

func edited(object []byte, e edit) []byte {
	out := bytes.Clone(object)
	switch e.Kind {
	case "none":
	case "xor":
		out[e.Offset] ^= byte(e.Value)
	case "set":
		out[e.Offset] = byte(e.Value)
	case "truncate":
		out = out[:len(out)-e.Value]
	case "append":
		out = append(out, make([]byte, e.Value)...)
	case "algorithm":
		out[1], out[2] = byte(e.Value>>8), byte(e.Value)
	default:
		panic(e.Kind)
	}
	return out
}

func verdict(ok bool, err error) string {
	switch {
	case err != nil:
		return "malformed"
	case ok:
		return "valid"
	default:
		return "invalid"
	}
}

func tamperedCases(s scheme, objects map[uint64][]byte, roots [][]byte) []tampered {
	leafSig := kes.MLDSA44Leaf.SignatureSize()
	body := pqcrypto.HeaderSize
	size := body + s.sum.SignatureSize()
	cases := []tampered{
		{"the genuine signature at period 32", 32, 32, 0, "message", edit{"none", 0, 0}, ""},
		{"the genuine signature at period 0", 0, 0, 0, "message", edit{"none", 0, 0}, ""},
		{"at the next period", 32, 33, 0, "message", edit{"none", 0, 0}, ""},
		{"at the period of the other half", 32, 0, 0, "message", edit{"none", 0, 0}, ""},
		{"at period 64, past the last", 63, 64, 0, "message", edit{"none", 0, 0}, ""},
		{"over another message", 32, 32, 0, "other", edit{"none", 0, 0}, ""},
		{"under the other seed's root", 32, 32, 1, "message", edit{"none", 0, 0}, ""},
		{"the leaf signature's first byte flipped", 32, 32, 0, "message",
			edit{"xor", body, 0x01}, ""},
		{"the first byte of z set to zero", 32, 32, 0, "message",
			edit{"set", body + 32, 0x00}, ""},
		{"a hint count above omega (non-canonical)", 32, 32, 0, "message",
			edit{"set", body + leafSig - 1, 0xff}, ""},
		{"the first child key after the leaf signature flipped", 32, 32, 0, "message",
			edit{"xor", body + leafSig, 0x80}, ""},
		{"the last byte flipped", 32, 32, 0, "message", edit{"xor", size - 1, 0x01}, ""},
		{"a byte short", 32, 32, 0, "message", edit{"truncate", 0, 1}, ""},
		{"a byte long", 32, 32, 0, "message", edit{"append", 0, 1}, ""},
		{"named as the other ML-DSA-44 KES scheme", 32, 32, 0, "message",
			edit{"algorithm", 0, int(s.other)}, ""},
		{"named as the FN-DSA-512 KES scheme of its form", 32, 32, 0, "message",
			edit{"algorithm", 0, int(s.fnDsa)}, ""},
		{"named as an ML-DSA-44 signature", 32, 32, 0, "message",
			edit{"algorithm", 0, int(pqcrypto.AlgMLDSA44)}, ""},
		{"of the public key kind", 32, 32, 0, "message", edit{"set", 3, 0x01}, ""},
		{"of version 2", 32, 32, 0, "message", edit{"set", 0, 0x02}, ""},
	}
	for i := range cases {
		c := &cases[i]
		msg := message
		if c.Message == "other" {
			msg = otherMessage
		}
		obj := edited(objects[c.SignaturePeriod], c.Edit)
		c.Verdict = verdict(pqcrypto.KESVerifyObject(roots[c.RootOfKey], c.VerifyPeriod, msg, obj))
	}
	return cases
}

func gen() {
	var kf0 bursa.KeyFile
	out := vectors{
		Gouroboros:   "v0.227.4-0.20261222175140-30d54e0c51e9",
		Bursa:        "v0.31.1-0.20261220182946-83c39ea122db",
		Go:           "go1.27.4",
		Message:      hex.EncodeToString(message),
		OtherMessage: hex.EncodeToString(otherMessage),
	}
	for _, s := range schemes {
		sv := schemeVectors{
			Genesis:             s.genesis,
			Algorithm:           int(s.alg),
			VerificationKeySize: 32,
			SignatureSize:       s.sum.SignatureSize(),
			SecretKeySize:       s.sum.SecretKeySize(),
		}
		var roots [][]byte
		objects := map[uint64][]byte{}
		for i, seed := range seeds() {
			k := key{Seed: hex.EncodeToString(seed)}
			root := walk(s.sum, seed, func(sk *kes.SumSecretKey) {
				obj := must(pqcrypto.KESSignObject(sk, sk.Period, message))
				kf, cbor := keyFileCbor(sk)
				kf0 = kf
				k.Periods = append(k.Periods, period{
					Period:          sk.Period,
					DataSHA256:      digest(sk.Data),
					SignatureSHA256: digest(obj),
					KeyFileSHA256:   digest(cbor),
				})
				for _, p := range fullPeriods {
					if p == sk.Period && i == 0 {
						k.Signatures = append(k.Signatures, signature{p, hex.EncodeToString(obj)})
						objects[p] = obj
					}
				}
			})
			k.Root = hex.EncodeToString(root)
			roots = append(roots, root)
			sv.Keys = append(sv.Keys, k)
		}
		sv.Tampered = tamperedCases(s, objects, roots)
		out.Schemes = append(out.Schemes, sv)
	}
	out.KeyFileType = kf0.Type
	out.KeyFileDescription = kf0.Description
	enc := json.NewEncoder(os.Stdout)
	enc.SetIndent("", "  ")
	must(0, enc.Encode(out))
}

type made struct {
	Scheme    string `json:"scheme"`
	Root      string `json:"root"`
	Period    uint64 `json:"period"`
	Message   string `json:"message"`
	Signature string `json:"signature"`
	KeyFile   string `json:"key_file_cbor"`
	Expected  string `json:"expected"`
}

type madeFile struct {
	Cases []made `json:"cases"`
}

// verify checks each case of an implementation's file: the signature object's
// verdict, and where the case carries a key file, that bursa reads it as a
// key of the scheme at the case's period whose root is the case's root and
// whose signature over the message is the case's signature.
func verify(path string) {
	var in madeFile
	must(0, json.Unmarshal(must(os.ReadFile(path)), &in))
	byName := map[string]scheme{}
	for _, s := range schemes {
		byName[s.genesis] = s
	}
	verdicts, files, failed := 0, 0, 0
	for i, c := range in.Cases {
		s, ok := byName[c.Scheme]
		if !ok {
			fmt.Printf("case %d: unknown scheme %q\n", i, c.Scheme)
			failed++
			continue
		}
		root := must(hex.DecodeString(c.Root))
		msg := must(hex.DecodeString(c.Message))
		sig := must(hex.DecodeString(c.Signature))
		got := verdict(pqcrypto.KESVerifyObject(root, c.Period, msg, sig))
		verdicts++
		if got != c.Expected {
			fmt.Printf("case %d (%s, period %d): %s, expected %s\n", i, c.Scheme, c.Period, got,
				c.Expected)
			failed++
		}
		if c.KeyFile == "" {
			continue
		}
		files++
		kf := bursa.KeyFile{
			Type:        "KesSigningKeyPQ_sum6kes_fndsa512_EXPERIMENTAL",
			Description: "KES Signing Key (post-quantum, experimental)",
			CborHex:     c.KeyFile,
		}
		at, data, err := bursa.ParsePQKESSigningKeyFile(kf)
		if err != nil {
			fmt.Printf("case %d: key file: %v\n", i, err)
			failed++
			continue
		}
		sk, err := s.sum.SecretKeyFromBytes(at, data)
		if err != nil || at != c.Period || !bytes.Equal(sk.PublicKey(), root) {
			fmt.Printf("case %d: key file at %d, err %v\n", i, at, err)
			failed++
			continue
		}
		again, err := pqcrypto.KESSignObject(sk, at, msg)
		if err != nil || !bytes.Equal(again, sig) {
			fmt.Printf("case %d: the key file's signature differs (%v)\n", i, err)
			failed++
		}
	}
	fmt.Printf("%d verdicts, %d key files, %d failed\n", verdicts, files, failed)
	if failed > 0 || verdicts == 0 {
		os.Exit(1)
	}
}

func main() {
	switch {
	case len(os.Args) == 2 && os.Args[1] == "gen":
		gen()
	case len(os.Args) == 3 && os.Args[1] == "verify":
		verify(os.Args[2])
	default:
		fmt.Fprintln(os.Stderr, "usage: generator gen | generator verify FILE")
		os.Exit(2)
	}
}
