// SPDX-License-Identifier: Apache-2.0

// Emits the FN-DSA-512 Leios vote vectors of fixtures/pq/dingo-fndsa-votes
// with Dingo's own code. It is no part of Dingo: copied into ledger/leios of
// blinklabs-io/dingo at 679bebd8fe6ed93027feb26840db3d7377411567, it runs as
// a test of that package, only when FNDSA_VECTORS_OUT names the output file.

package leios

import (
	"bufio"
	"bytes"
	"crypto/sha512"
	"encoding/binary"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"io"
	"os"
	"runtime"
	"runtime/debug"
	"strings"
	"testing"

	"github.com/blinklabs-io/gouroboros/cbor"
	lcommon "github.com/blinklabs-io/gouroboros/ledger/common"
	"github.com/blinklabs-io/gouroboros/ledger/dijkstra"
	"github.com/blinklabs-io/gouroboros/pqcrypto"
	oleiosnotify "github.com/blinklabs-io/gouroboros/protocol/leiosnotify"
	"github.com/pornin/go-fn-dsa/fndsa"
)

type hx []byte

func (h hx) MarshalJSON() ([]byte, error) {
	return json.Marshal(hex.EncodeToString(h))
}

func errStr(err error) string {
	if err == nil {
		return ""
	}
	return err.Error()
}

type zzCountingReader struct {
	r     io.Reader
	n     int
	calls int
}

func (c *zzCountingReader) Read(p []byte) (int, error) {
	n, err := c.r.Read(p)
	c.n += n
	c.calls++
	return n, err
}

func zzSeq(start byte, n int) []byte {
	out := make([]byte, n)
	for i := range out {
		out[i] = start + byte(i)
	}
	return out
}

func zzKey(t *testing.T, seed []byte) *VoteSigningKey {
	t.Helper()
	k, err := NewPQVoteSigningKey(seed)
	if err != nil {
		t.Fatal(err)
	}
	return k
}

func zzSeatSeed(seat int) []byte { return bytes.Repeat([]byte{byte(seat)}, 32) }

// zzCommittee is an n-seat committee of equal stake, as
// certificate_scale_bench_test.go's scaleCommittee builds one: seat i is the
// pool whose 28-byte key hash starts with the big-endian uint32 i+1.
func zzCommittee(t *testing.T, n int) *Committee {
	t.Helper()
	stakes := make(map[string]uint64, n)
	for i := range n {
		hash := make([]byte, 28)
		binary.BigEndian.PutUint32(hash, uint32(i+1)) //nolint:gosec
		stakes[hex.EncodeToString(hash)] = 1000
	}
	c, err := ComputeCommittee(5, 3, stakes, uint64(n)*1000, uint64(n)) //nolint:gosec
	if err != nil {
		t.Fatal(err)
	}
	return c
}

func zzBits(size uint64, ids ...uint64) []byte {
	b := make([]byte, lcommon.LeiosSignerBitfieldSize(size))
	for _, id := range ids {
		b[id/8] |= 1 << (7 - id%8)
	}
	return b
}

type zzEntry struct {
	id  uint16
	len int // -1: the signature's own length
	sig []byte
}

func zzListBody(entries ...zzEntry) []byte {
	var body []byte
	for _, e := range entries {
		l := len(e.sig)
		if e.len >= 0 {
			l = e.len
		}
		body = binary.BigEndian.AppendUint16(body, e.id)
		body = binary.BigEndian.AppendUint16(body, uint16(l)) //nolint:gosec
		body = append(body, e.sig...)
	}
	return body
}

func zzRawObject(version byte, alg pqcrypto.AlgID, kind pqcrypto.Kind, body []byte) []byte {
	out := []byte{version, byte(uint16(alg) >> 8), byte(alg), byte(kind)}
	return append(out, body...)
}

func zzGoModVersion(path string) string {
	f, err := os.Open("../../go.mod")
	if err != nil {
		return "unreadable: " + err.Error()
	}
	defer f.Close()
	s := bufio.NewScanner(f)
	for s.Scan() {
		fields := strings.Fields(s.Text())
		if len(fields) >= 2 && fields[0] == path {
			return fields[1]
		}
		if len(fields) >= 3 && fields[0] == "require" && fields[1] == path {
			return fields[2]
		}
	}
	return "not found"
}

func zzBuildInfoVersion(path string) string {
	info, ok := debug.ReadBuildInfo()
	if !ok {
		return "no build info"
	}
	for _, d := range info.Deps {
		if d.Path == path {
			if d.Replace != nil {
				return d.Version + " => " + d.Replace.Path + " " + d.Replace.Version
			}
			return d.Version
		}
	}
	return "not in build info"
}

func TestEmitFnDsaVectors(t *testing.T) {
	outPath := os.Getenv("FNDSA_VECTORS_OUT")
	if outPath == "" {
		t.Skip("FNDSA_VECTORS_OUT not set")
	}
	fail := func(err error) {
		t.Helper()
		if err != nil {
			t.Fatal(err)
		}
	}
	doc := map[string]any{}
	notes := []string{}

	doc["provenance"] = map[string]any{
		"dingoCommit":          os.Getenv("DINGO_COMMIT"),
		"gouroborosGoMod":      zzGoModVersion("github.com/blinklabs-io/gouroboros"),
		"gouroborosBuildInfo":  zzBuildInfoVersion("github.com/blinklabs-io/gouroboros"),
		"goFnDsaGoMod":         zzGoModVersion("github.com/pornin/go-fn-dsa"),
		"goFnDsaBuildInfo":     zzBuildInfoVersion("github.com/pornin/go-fn-dsa"),
		"goVersion":            runtime.Version(),
		"emitter":              "ledger/leios/zz_fndsa_vectors_test.go TestEmitFnDsaVectors (untracked, package leios)",
		"voteDomain":           hx(pqVoteDomain),
		"keyProofDomain":       hx(pqKeyProofDomain),
		"voteDomainText":       pqVoteDomain,
		"keyProofDomainText":   pqKeyProofDomain,
		"signedBytes":          "FN-DSA-512 (logn 9) pure, DOMAIN_NONE (empty ctx), id 0, over domain || message (pq.go signPQDomain)",
		"objectHeader":         "version 0x01 || alg uint16 BE || kind (0x01 public key, 0x02 signature); FN-DSA-512 alg 0xf001, vote list alg 0xf301",
		"randomizedFieldsNote": "signatures outside deterministicSignatures use a nil reader (crypto/rand) as Dingo does, so they differ per run; verify them, do not compare bytes",
	}

	seeds := []struct {
		name string
		seed []byte
	}{
		{"seq00-1f", zzSeq(0x00, 32)},
		{"ff-x32", bytes.Repeat([]byte{0xff}, 32)},
		{"00-x32", bytes.Repeat([]byte{0x00}, 32)},
	}

	// keys
	var keys []map[string]any
	for _, s := range seeds {
		k := zzKey(t, s.seed)
		obj, err := pqcrypto.PublicKeyObject(pqcrypto.AlgFNDSA512, s.seed)
		fail(err)
		keys = append(keys, map[string]any{
			"name":                           s.name,
			"seed":                           hx(s.seed),
			"publicKey":                      hx(k.PublicKeyBytes()),
			"publicKeySize":                  len(k.PublicKeyBytes()),
			"matchesPqcryptoPublicKeyObject": bytes.Equal(obj, k.PublicKeyBytes()),
		})
	}
	doc["keys"] = keys

	// deterministic signatures
	rbHash := lcommon.NewBlake2b256(zzSeq(0x10, 32))
	entropySeq := zzSeq(0x00, 40)
	entropyA5 := bytes.Repeat([]byte{0xa5}, 40)
	detCases := []struct {
		name    string
		seed    []byte
		entropy []byte
		domain  string
		dname   string
		msg     []byte
	}{
		{"vote, seed 00..1f, entropy 00..27, message rbHash 10..2f", seeds[0].seed, entropySeq, pqVoteDomain, "vote", PrototypeVoteMessageBytes(rbHash)},
		{"vote, seed ff x32, entropy a5 x40, message rbHash 10..2f", seeds[1].seed, entropyA5, pqVoteDomain, "vote", PrototypeVoteMessageBytes(rbHash)},
		{"keyProof, seed 00 x32, entropy 00..27, message its own public key object", seeds[2].seed, entropySeq, pqKeyProofDomain, "keyProof", zzKey(t, seeds[2].seed).PublicKeyBytes()},
	}
	var dets []map[string]any
	allForty := true
	for _, c := range detCases {
		k := zzKey(t, c.seed)
		data := append([]byte(c.domain), c.msg...)
		// Exactly 40 bytes in the reader, counted.
		cr := &zzCountingReader{r: bytes.NewReader(c.entropy)}
		raw, err := fndsa.Sign(cr, k.pq.sk, fndsa.DOMAIN_NONE, 0, data)
		fail(err)
		sig, err := pqcrypto.Encode(pqcrypto.AlgFNDSA512, pqcrypto.KindSignature, raw)
		fail(err)
		// The same entropy with 24 more bytes behind it: Sign must consume
		// only 40 and produce the same signature.
		long := append(append([]byte{}, c.entropy...), bytes.Repeat([]byte{0x5a}, 24)...)
		cr2 := &zzCountingReader{r: bytes.NewReader(long)}
		raw2, err := fndsa.Sign(cr2, k.pq.sk, fndsa.DOMAIN_NONE, 0, data)
		fail(err)
		verifyErr := verifyPQDomain(k.PublicKeyBytes(), c.domain, c.msg, sig)
		if cr.n != 40 || cr2.n != 40 {
			allForty = false
		}
		dets = append(dets, map[string]any{
			"name":                      c.name,
			"seed":                      hx(c.seed),
			"publicKey":                 hx(k.PublicKeyBytes()),
			"entropy":                   hx(c.entropy),
			"domain":                    c.dname,
			"message":                   hx(c.msg),
			"signedBytes":               hx(data),
			"signature":                 hx(sig),
			"signatureSize":             len(sig),
			"entropyBytesRead":          cr.n,
			"entropyReadCalls":          cr.calls,
			"entropyBytesReadFrom64":    cr2.n,
			"sameSignatureWithLongerRd": bytes.Equal(raw, raw2),
			"verifies":                  verifyErr == nil,
			"verifyError":               errStr(verifyErr),
		})
	}
	doc["deterministicSignatures"] = dets
	if !allForty {
		notes = append(notes, "fndsa.Sign did NOT read exactly 40 bytes in some case")
	}

	// registrations
	var regs []map[string]any
	for _, s := range seeds {
		k := zzKey(t, s.seed)
		reg, err := k.PQRegistration()
		fail(err)
		reg2, err := k.PQRegistration()
		fail(err)
		pub, verr := verifiedPQLeiosKey(reg)
		regCbor, err := cbor.Encode(reg)
		fail(err)
		enc, encErr := lcommon.DijkstraBlsKeyEncodingOf(*reg)
		regs = append(regs, map[string]any{
			"name":                     s.name,
			"seed":                     hx(s.seed),
			"publicKey":                hx(reg.PublicKey),
			"possessionProof":          hx(reg.PossessionProof),
			"possessionProofSize":      len(reg.PossessionProof),
			"random":                   true,
			"proofDiffersAcrossCalls":  !bytes.Equal(reg.PossessionProof, reg2.PossessionProof),
			"leiosKeyCbor":             hx(regCbor),
			"gouroborosKeyEncoding":    fmt.Sprintf("%v", enc),
			"gouroborosKeyEncodingErr": errStr(encErr),
			"accepted":                 verr == nil && bytes.Equal(pub, reg.PublicKey),
			"error":                    errStr(verr),
		})
	}
	doc["registrations"] = regs

	// votes
	var votes []map[string]any
	voteKey := zzKey(t, seeds[0].seed)
	for _, voterId := range []uint64{0, 5} {
		msg := PrototypeVoteMessageBytes(rbHash)
		sig, err := SignVote(voteKey, msg)
		fail(err)
		vote := lcommon.LeiosPrototypeVote{AnnouncingRbHash: rbHash, VoterId: voterId, VoteSignature: sig}
		voteCbor, err := cbor.Encode(vote)
		fail(err)
		offer := oleiosnotify.NewMsgVotesOfferPrototype([]lcommon.LeiosPrototypeVote{vote})
		wire, err := cbor.Encode(offer)
		fail(err)
		back, decErr := oleiosnotify.NewMsgFromCbor(oleiosnotify.MessageTypeVotesOffer, wire)
		roundTrip := false
		if decErr == nil {
			if m, ok := back.(*oleiosnotify.MsgVotesOffer); ok && len(m.PrototypeVotes) == 1 {
				v := m.PrototypeVotes[0]
				roundTrip = v.AnnouncingRbHash == rbHash && v.VoterId == voterId && bytes.Equal(v.VoteSignature, sig)
			}
		}
		verr := VerifyPQVoteSignature(voteKey.PublicKeyBytes(), msg, sig)
		votes = append(votes, map[string]any{
			"seed":             hx(seeds[0].seed),
			"publicKey":        hx(voteKey.PublicKeyBytes()),
			"voterId":          voterId,
			"rbHash":           hx(rbHash.Bytes()),
			"message":          hx(msg),
			"signature":        hx(sig),
			"signatureSize":    len(sig),
			"voteCbor":         hx(voteCbor),
			"offerMessageCbor": hx(wire),
			"offerEncoding":    "cbor.Encode(oleiosnotify.NewMsgVotesOfferPrototype([]lcommon.LeiosPrototypeVote{vote})) = MsgVotesOffer.MarshalCBOR -> encodeVotesOffer: [7, [[rbHash, voterId, signature]]]; protocol.enqueueMessage sends cbor.Encode(msg)",
			"offerDecodesBack": roundTrip,
			"offerDecodeError": errStr(decErr),
			"verifies":         verr == nil,
			"verifyError":      errStr(verr),
		})
	}
	doc["votes"] = votes

	// certificates
	ebHash := lcommon.NewBlake2b256(zzSeq(0x40, 32))
	const certSlot = 100
	var certs []map[string]any
	for _, cc := range []struct {
		size   int
		voters []uint64
	}{{3, []uint64{0, 2}}, {9, []uint64{0, 1, 7, 8}}, {900, []uint64{0, 1, 2}}} {
		committee := zzCommittee(t, cc.size)
		msg := PrototypeVoteMessageBytes(rbHash)
		var vv []VerifiedVote
		var voterOut []map[string]any
		seatKeys := map[uint64]*VoteSigningKey{}
		for _, id := range cc.voters {
			k := zzKey(t, zzSeatSeed(int(id)))
			seatKeys[id] = k
			sig, err := SignVote(k, msg)
			fail(err)
			vv = append(vv, VerifiedVote{VoterId: id, Signature: sig})
			m, _ := committee.Member(id)
			voterOut = append(voterOut, map[string]any{
				"voterId":     id,
				"seed":        hx(zzSeatSeed(int(id))),
				"publicKey":   hx(k.PublicKeyBytes()),
				"poolKeyHash": hx(m.PoolKeyHash),
				"signature":   hx(sig),
			})
		}
		cert, err := BuildPQEbCertificate(certSlot, ebHash, committee, vv)
		fail(err)
		decoded, decErr := decodePQVoteList(cert.Signers, cert.AggregatedSignature, committee.Size())
		var perMsg []map[string]any
		if decErr == nil {
			vk := make([]voterKey, len(decoded))
			for i, d := range decoded {
				vk[i] = voterKey{pq: seatKeys[d.voterId].PublicKeyBytes()}
			}
			for i, m := range PrototypeCertificateMessages(rbHash) {
				e := verifyPQVotes(decoded, vk, m)
				perMsg = append(perMsg, map[string]any{
					"index":    i,
					"message":  hx(m),
					"verifies": e == nil,
					"error":    errStr(e),
				})
			}
		}
		dc := dijkstra.DijkstraLeiosCertificate{Signers: cert.Signers, AggregatedSignature: cert.AggregatedSignature}
		dcCbor, err := dc.MarshalCBOR()
		fail(err)
		var dcBack dijkstra.DijkstraLeiosCertificate
		dcErr := dcBack.UnmarshalCBOR(dcCbor)
		if dcErr == nil {
			dcErr = dcBack.Validate(committee.Size())
		}
		ebCbor, err := cert.MarshalCBOR()
		fail(err)
		certs = append(certs, map[string]any{
			"committeeSize":                cc.size,
			"committeeRule":                "ComputeCommittee(epoch 5, snapshot 3, equal stake 1000 each, total size*1000, size): seat i is pool key hash uint32BE(i+1) || 24 zero bytes; seat i's vote key is NewPQVoteSigningKey(byte(i) x 32)",
			"voters":                       voterOut,
			"rbHash":                       hx(rbHash.Bytes()),
			"ebHash":                       hx(ebHash.Bytes()),
			"slotNo":                       certSlot,
			"signers":                      hx(cert.Signers),
			"voteList":                     hx(cert.AggregatedSignature),
			"voteListSize":                 len(cert.AggregatedSignature),
			"decodeError":                  errStr(decErr),
			"validates":                    perMsg,
			"validatesNote":                "decodePQVoteList(signers, voteList, committeeSize) then verifyPQVotes over each PrototypeCertificateMessages(rbHash): index 0 bare rbHash, index 1 CBOR 5820||rbHash; validatePQCertificate (manager.go) accepts when any message verifies",
			"dijkstraCertificateCbor":      hx(dcCbor),
			"dijkstraCertificateRoundTrip": errStr(dcErr),
			"leiosEbCertificateCbor":       hx(ebCbor),
			"cborNote":                     "dijkstraCertificateCbor is the block-body leios_certificate [signers, aggregated_signature] (gouroboros ledger/dijkstra DijkstraLeiosCertificate); leiosEbCertificateCbor is gouroboros' LeiosEbCertificate helper [slot, ebHash, signers, sig], not a block field",
		})
	}
	doc["certificates"] = certs

	// vote list cases, committee of 3, seat keys byte(i) x 32, votes over rbHash
	vmsg := PrototypeVoteMessageBytes(rbHash)
	seat := func(id uint64) []byte {
		s, err := SignVote(zzKey(t, zzSeatSeed(int(id))), vmsg)
		fail(err)
		return s
	}
	s0, s1, s2 := seat(0), seat(1), seat(2)
	voteListObj := func(body []byte) []byte {
		o, err := pqcrypto.Encode(pqcrypto.AlgFNDSA512VoteList, pqcrypto.KindSignature, body)
		fail(err)
		return o
	}
	valid02 := zzListBody(zzEntry{0, -1, s0}, zzEntry{2, -1, s2})
	blsKey, err := ParseVoteSigningKey(hex.EncodeToString(append(make([]byte, 31), 1)))
	fail(err)
	blsSig, err := SignVote(blsKey, vmsg)
	fail(err)
	mlSeed := zzSeq(0x80, 32)
	mlSig, err := pqcrypto.SignObject(pqcrypto.AlgMLDSA44, mlSeed, append([]byte(pqVoteDomain), vmsg...))
	fail(err)
	type lc struct {
		name    string
		size    uint64
		signers []byte
		list    []byte
	}
	const n3 = 3
	lcs := []lc{
		{"valid: voters 0 and 2", n3, zzBits(n3, 0, 2), voteListObj(valid02)},
		{"valid: voters 0, 1 and 2", n3, zzBits(n3, 0, 1, 2), voteListObj(zzListBody(zzEntry{0, -1, s0}, zzEntry{1, -1, s1}, zzEntry{2, -1, s2}))},
		{"truncated entry header: 1 trailing byte", n3, zzBits(n3, 0, 2), voteListObj(append(append([]byte{}, valid02...), 0x00))},
		{"truncated entry header: 2 trailing bytes", n3, zzBits(n3, 0, 2), voteListObj(append(append([]byte{}, valid02...), 0x00, 0x01))},
		{"truncated entry header: 3 trailing bytes", n3, zzBits(n3, 0, 2), voteListObj(append(append([]byte{}, valid02...), 0x00, 0x01, 0x02))},
		{"zero signature length", n3, zzBits(n3, 0, 2), voteListObj(zzListBody(zzEntry{0, 0, nil}, zzEntry{2, -1, s2}))},
		{"signature length past end (671 claimed, 670 present)", n3, zzBits(n3, 0, 2), voteListObj(zzListBody(zzEntry{0, -1, s0}, zzEntry{2, len(s2) + 1, s2}))},
		{"signature length past end (header only, 670 claimed)", n3, zzBits(n3, 0, 2), voteListObj(append(zzListBody(zzEntry{0, -1, s0}), 0x00, 0x02, 0x02, 0x9e))},
		{"voter id >= committee size", n3, zzBits(n3, 0, 2), voteListObj(zzListBody(zzEntry{0, -1, s0}, zzEntry{3, -1, s2}))},
		{"not ascending", n3, zzBits(n3, 0, 2), voteListObj(zzListBody(zzEntry{2, -1, s2}, zzEntry{0, -1, s0}))},
		{"duplicate voter", n3, zzBits(n3, 0), voteListObj(zzListBody(zzEntry{0, -1, s0}, zzEntry{0, -1, s0}))},
		{"bitfield sets more seats than listed", n3, zzBits(n3, 0, 1, 2), voteListObj(valid02)},
		{"bitfield sets fewer seats than listed", n3, zzBits(n3, 0), voteListObj(valid02)},
		{"listed voter whose bit is clear (equal counts)", n3, zzBits(n3, 0, 1), voteListObj(valid02)},
		{"list is a 48-byte BLS signature", n3, zzBits(n3, 0, 2), blsSig},
		{"list is an FN-DSA-512 signature object (alg 0xf001)", n3, zzBits(n3, 0), s0},
		{"vote-list alg with kind PublicKey", n3, zzBits(n3, 0, 2), zzRawObject(pqcrypto.Version, pqcrypto.AlgFNDSA512VoteList, pqcrypto.KindPublicKey, valid02)},
		{"vote-list object with empty body", n3, zzBits(n3, 0, 2), zzRawObject(pqcrypto.Version, pqcrypto.AlgFNDSA512VoteList, pqcrypto.KindSignature, nil)},
		{"vote-list object with version 0x02", n3, zzBits(n3, 0, 2), zzRawObject(0x02, pqcrypto.AlgFNDSA512VoteList, pqcrypto.KindSignature, valid02)},
		{"padding bit beyond committee size set (seat 7 of a 3-seat bitfield)", n3, func() []byte { b := zzBits(n3, 0, 2); b[0] |= 0x01; return b }(), voteListObj(valid02)},
		{"signer bitfield one byte too long", n3, append(zzBits(n3, 0, 2), 0x00), voteListObj(valid02)},
		{"entry that is 8 bytes, not a signature object", n3, zzBits(n3, 0, 2), voteListObj(zzListBody(zzEntry{0, -1, s0}, zzEntry{2, -1, bytes.Repeat([]byte{0xaa}, 8)}))},
		{"entry that is an ML-DSA-44 signature object", n3, zzBits(n3, 0, 2), voteListObj(zzListBody(zzEntry{0, -1, s0}, zzEntry{2, -1, mlSig}))},
		{"entry signed by another key (seat 1's key at seat 2)", n3, zzBits(n3, 0, 2), voteListObj(zzListBody(zzEntry{0, -1, s0}, zzEntry{2, -1, s1}))},
		{"entry with one bit flipped in the last byte", n3, zzBits(n3, 0, 2), voteListObj(zzListBody(zzEntry{0, -1, s0}, zzEntry{2, -1, func() []byte { f := append([]byte{}, s2...); f[len(f)-1] ^= 0x01; return f }()}))},
	}
	var lout []map[string]any
	for _, c := range lcs {
		got, derr := decodePQVoteList(c.signers, c.list, c.size)
		ids := []uint64{}
		var verifyBare map[string]any
		if derr == nil {
			vk := make([]voterKey, len(got))
			for i, v := range got {
				ids = append(ids, v.voterId)
				vk[i] = voterKey{pq: zzKey(t, zzSeatSeed(int(v.voterId))).PublicKeyBytes()}
			}
			e := verifyPQVotes(got, vk, vmsg)
			verifyBare = map[string]any{"verifies": e == nil, "error": errStr(e)}
		}
		sigShape := lcommon.ValidateLeiosSignature("Dijkstra Leios certificate aggregated signature", c.list)
		bitfield := lcommon.ValidateLeiosSignerBitfield(c.signers, c.size)
		lout = append(lout, map[string]any{
			"name":          c.name,
			"committeeSize": c.size,
			"signers":       hx(c.signers),
			"list":          hx(c.list),
			"accepted":      derr == nil,
			"error":         errStr(derr),
			"decodedVoters": ids,
			"prefilter": map[string]any{
				"note":                   "the checks ValidateDijkstraCertificate runs before decodePQVoteList (manager.go:1641-1649); failing either wraps ErrInvalidCertificate",
				"validateLeiosSignature": errStr(sigShape),
				"validateSignerBitfield": errStr(bitfield),
			},
			"verifyOverBareRbHash": verifyBare,
		})
	}
	doc["voteListCases"] = lout
	doc["voteListCasesNote"] = "committee of 3; seat i's key is NewPQVoteSigningKey(byte(i) x 32); entry signatures are SignVote over the bare rbHash 10..2f (random per run); verifyOverBareRbHash is verifyPQVotes with the seat keys, only for lists decodePQVoteList accepts"

	// key cases
	kA := zzKey(t, seeds[0].seed)
	kB := zzKey(t, seeds[1].seed)
	regA, err := kA.PQRegistration()
	fail(err)
	regB, err := kB.PQRegistration()
	fail(err)
	overB, err := signPQDomain(kA, pqKeyProofDomain, kB.PublicKeyBytes())
	fail(err)
	voteDomainProof, err := signPQDomain(kA, pqVoteDomain, kA.PublicKeyBytes())
	fail(err)
	mlPub, err := pqcrypto.PublicKeyObject(pqcrypto.AlgMLDSA44, mlSeed)
	fail(err)
	mlProof, err := pqcrypto.SignObject(pqcrypto.AlgMLDSA44, mlSeed, append([]byte(pqKeyProofDomain), mlPub...))
	fail(err)
	r48 := sha512.Sum512([]byte("scarab fndsa vectors: 48 random bytes"))
	truncProof := append([]byte{}, regA.PossessionProof[:len(regA.PossessionProof)-1]...)
	kcs := []struct {
		name  string
		pub   []byte
		proof []byte
	}{
		{"valid (seed 00..1f)", regA.PublicKey, regA.PossessionProof},
		{"another key's own proof (seed ff x32's registration proof)", regA.PublicKey, regB.PossessionProof},
		{"proof by this key over another key's public key", regA.PublicKey, overB},
		{"proof with the vote domain instead of the key-proof domain", regA.PublicKey, voteDomainProof},
		{"ML-DSA-44 public key object (alg 0x0001) with its own valid ML-DSA-44 key-proof-domain proof", mlPub, mlProof},
		{"48 bytes (not an object) as public key, valid proof of seed 00..1f", r48[:48], regA.PossessionProof},
		{"proof truncated by one byte", regA.PublicKey, truncProof},
		{"proof is a vote-list object", regA.PublicKey, voteListObj(zzListBody(zzEntry{0, -1, regA.PossessionProof}))},
	}
	var kout []map[string]any
	for _, c := range kcs {
		_, kerr := verifiedPQLeiosKey(&lcommon.LeiosKey{PublicKey: c.pub, PossessionProof: c.proof})
		kout = append(kout, map[string]any{
			"name":            c.name,
			"publicKey":       hx(c.pub),
			"possessionProof": hx(c.proof),
			"accepted":        kerr == nil,
			"error":           errStr(kerr),
		})
	}
	doc["keyCases"] = kout
	doc["notes"] = notes

	out, err := json.MarshalIndent(doc, "", "  ")
	fail(err)
	fail(os.WriteFile(outPath, append(out, '\n'), 0o644))
	t.Logf("wrote %s (%d bytes)", outPath, len(out))
}
