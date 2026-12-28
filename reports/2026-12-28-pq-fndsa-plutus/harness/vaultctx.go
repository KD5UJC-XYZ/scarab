package main

import (
	"bufio"
	"fmt"
	"math/rand/v2"
	"strings"

	"github.com/blinklabs-io/plutigo/data"
	"github.com/pornin/go-fn-dsa/fndsa"
)

var vaultVariants = []string{"good", "good-2out", "sig-flip", "outputs-changed", "replay", "pk-flip", "other-key"}

func vaultCtx(w *bufio.Writer, keysFile, seed string, n int, vaultFile, variants string) error {
	if seed == "" {
		return fmt.Errorf("-seed is required")
	}
	krows, err := readTSV(keysFile)
	if err != nil {
		return err
	}
	if n > len(krows) {
		n = len(krows)
	}
	vh := make([]byte, 28)
	if vaultFile != "" {
		_, vb, _, err := loadProgram(vaultFile)
		if err != nil {
			return err
		}
		if vh, _, err = scriptHash(vb); err != nil {
			return err
		}
	}
	vs := vaultVariants
	if variants != "" {
		vs = strings.Split(variants, ",")
	}
	seedHash := blake2b256([]byte("fndsa-plutus vaultctx " + seed))
	r := rand.New(rand.NewChaCha8([32]byte(seedHash)))
	fmt.Fprintln(w, "id\texpect\targs")
	for k := 0; k < n; k++ {
		sk, pk := unhex(krows[k][1]), unhex(krows[k][2])
		osk := unhex(krows[(k+1)%len(krows)][1])
		for _, v := range vs {
			id := fmt.Sprintf("%s|%s", krows[k][0], v)
			expect := "error"
			own := outRef(randBytes(r, 32), int64(r.IntN(4)))
			locked := 2_000_000 + int64(r.IntN(9_998_000_000))
			payee := txOut(keyAddr(randBytes(r, 28)), value(locked-1_000_000), con(0))
			outputs := []data.PlutusData{payee}
			if v == "good-2out" {
				outputs = append(outputs, txOut(keyAddr(randBytes(r, 28)), value(500_000), con(0)))
			}
			msgOutputs, signOwn, datumPk, signer := outputs, own, pk, sk
			switch v {
			case "good", "good-2out":
				expect = "unit"
			case "outputs-changed":
				outputs = []data.PlutusData{txOut(keyAddr(randBytes(r, 28)), value(locked-1_000_000), con(0))}
			case "replay":
				own = outRef(randBytes(r, 32), 0)
			case "pk-flip":
				datumPk = append([]byte(nil), pk...)
				datumPk[1+r.IntN(len(pk)-1)] ^= 1 << r.UintN(8)
			case "other-key":
				signer = osk
			case "sig-flip":
			default:
				return fmt.Errorf("unknown variant %q", v)
			}
			msgData, err := data.Encode(list(signOwn, list(msgOutputs...)))
			if err != nil {
				return err
			}
			msg := blake2b256(msgData)
			sig, err := fndsa.Sign(shakeReader("fndsa-plutus", "vaultctx", seed, id), signer, fndsa.DOMAIN_NONE, 0, msg)
			if err != nil {
				return err
			}
			if v == "sig-flip" {
				sig = append([]byte(nil), sig...)
				sig[r.IntN(len(sig))] ^= 1 << r.UintN(8)
			}
			vaultOut := txOut(scriptAddr(vh), value(locked), inline(bs(datumPk)))
			ins := []data.PlutusData{txInInfo(own, vaultOut)}
			reds := [][2]data.PlutusData{{con(1, own), bs(sig)}}
			ti := txInfo(ins, nil, outputs, emptyMap(), reds, randBytes(r, 32))
			ctx := con(0, ti, bs(sig), con(1, own, con(0, bs(datumPk))))
			enc, err := data.Encode(ctx)
			if err != nil {
				return err
			}
			fmt.Fprintf(w, "%s\t%s\td:%x\n", id, expect, enc)
		}
	}
	return nil
}
