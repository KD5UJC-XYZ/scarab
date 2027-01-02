// SPDX-License-Identifier: Apache-2.0

// Writes fixtures/pq/dingo-fndsa-votes/pool-registration.json: what the POOL
// rule of gouroboros does with a Dijkstra pool registration whose leiosKey is
// an FN-DSA-512 key of Dingo's own vote code, registrations[0] of
// fixtures/pq/dingo-fndsa-votes/vectors.json, and the certificate's CBOR as
// gouroboros writes it. It is no part of gouroboros: copied into ledger/dijkstra
// of blinklabs-io/gouroboros at bf8e77665412 (the pin of Dingo 679bebd), it
// runs as `PQ_VECTORS=vectors.json PQ_POOL_OUT=pool-registration.json go test
// -run TestZzPqPoolRegistration ./ledger/dijkstra/`, with the package's own
// test helpers (testPoolRegistrationTx, futurePoolLedgerState,
// poolKeyEncodingState).

package dijkstra

import (
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"testing"

	"github.com/blinklabs-io/gouroboros/cbor"
	"github.com/blinklabs-io/gouroboros/ledger/common"
	mockledger "github.com/blinklabs-io/ouroboros-mock/ledger"
	"github.com/stretchr/testify/require"
)

type zzHex []byte

func (h zzHex) MarshalJSON() ([]byte, error) { return json.Marshal(hex.EncodeToString(h)) }

func zzErr(err error) string {
	if err == nil {
		return ""
	}
	return err.Error()
}

func zzVerdict(err error) string {
	var enc *BlsKeyWrongEncodingError
	var pop *BlsKeyInvalidProofOfPossessionError
	var cfg *common.ValidationError
	switch {
	case err == nil:
		return "accepted"
	case errors.As(err, &enc):
		return fmt.Sprintf("BlsKeyWrongEncoding(expected=%s, actual=%s)", enc.Expected, enc.Actual)
	case errors.As(err, &pop):
		return "BlsKeyInvalidProofOfPossession"
	case errors.As(err, &cfg) && cfg.Type == common.ValidationErrorTypeConfiguration:
		return "configuration error"
	default:
		return "other error"
	}
}

func TestZzPqPoolRegistration(t *testing.T) {
	vectors, out := os.Getenv("PQ_VECTORS"), os.Getenv("PQ_POOL_OUT")
	if vectors == "" || out == "" {
		t.Skip("PQ_VECTORS and PQ_POOL_OUT not set")
	}
	raw, err := os.ReadFile(vectors)
	require.NoError(t, err)
	var doc struct {
		Registrations []struct {
			Name            string `json:"name"`
			PublicKey       string `json:"publicKey"`
			PossessionProof string `json:"possessionProof"`
		} `json:"registrations"`
	}
	require.NoError(t, json.Unmarshal(raw, &doc))
	require.NotEmpty(t, doc.Registrations)
	reg := doc.Registrations[0]
	pub, err := hex.DecodeString(reg.PublicKey)
	require.NoError(t, err)
	proof, err := hex.DecodeString(reg.PossessionProof)
	require.NoError(t, err)
	pq := common.LeiosKey{PublicKey: pub, PossessionProof: proof}
	encoding, encErr := common.DijkstraBlsKeyEncodingOf(pq)
	require.NoError(t, encErr)

	base := futurePoolLedgerState{
		LedgerState: mockledger.NewLedgerStateBuilder().WithNetworkId(0).Build(),
	}
	pp := &DijkstraProtocolParameters{}
	pp.ProtocolVersion.Major = 12
	pp.MinPoolCost = 340_000_000

	type result struct {
		Name    string `json:"name"`
		Verdict string `json:"verdict"`
		Error   string `json:"error"`
	}
	var results []result
	run := func(name string, tx *DijkstraTransaction, ls common.LedgerState) {
		err := UtxoValidatePoolCertificates(tx, 0, ls, pp)
		results = append(results, result{name, zzVerdict(err), zzErr(err)})
	}
	for _, sub := range []bool{false, true} {
		where := "top-level"
		if sub {
			where = "sub-transaction"
		}
		run("FN-DSA-512 leiosKey, default (Dingo's) encoding, "+where, testPoolRegistrationTx(t, &pq, sub), base)
		run("no leiosKey, default encoding, "+where, testPoolRegistrationTx(t, nil, sub), base)
		run("FN-DSA-512 leiosKey, default encoding, block ledger state, "+where,
			testPoolRegistrationTx(t, &pq, sub), common.NewBlockLedgerState(base))
		run("FN-DSA-512 leiosKey, a post-quantum encoding provider, "+where, testPoolRegistrationTx(t, &pq, sub),
			poolKeyEncodingState{LedgerState: base, encoding: common.DijkstraBlsKeyEncodingPostQuantum})
	}
	// the certificate's CBOR as gouroboros writes it, and its decoding back
	// with an empty relay list: the helper leaves the relays nil, which gouroboros
	// writes as null, a form no ledger reads; the POOL rule above reads no relay
	cert := testPoolRegistrationTx(t, &pq, false).Body.TxCertificates[0].Certificate.(*common.PoolRegistrationCertificate)
	cert.Relays = []common.PoolRelay{}
	certCbor, err := cbor.Encode(cert)
	require.NoError(t, err)
	var back common.PoolRegistrationCertificate
	decodeErr := back.UnmarshalCBOR(certCbor)
	keyless := *cert
	keyless.LeiosKey = nil
	keylessCbor, err := cbor.Encode(&keyless)
	require.NoError(t, err)

	doc2 := map[string]any{
		"provenance":             "gouroboros bf8e77665412 (Dingo 679bebd's pin), ledger/dijkstra UtxoValidatePoolCertificates; the key is registrations[0] of Scarab's fixtures/pq/dingo-fndsa-votes/vectors.json (Dingo's PQRegistration)",
		"keyName":                reg.Name,
		"keyEncoding":            encoding.String(),
		"results":                results,
		"certificateCbor":        zzHex(certCbor),
		"certificateDecodes":     decodeErr == nil,
		"certificateDecodeErr":   zzErr(decodeErr),
		"decodedKeyEqual":        decodeErr == nil && back.LeiosKey != nil && string(back.LeiosKey.PublicKey) == string(pub),
		"keylessCertificateCbor": zzHex(keylessCbor),
	}
	data, err := json.MarshalIndent(doc2, "", "  ")
	require.NoError(t, err)
	require.NoError(t, os.WriteFile(out, append(data, '\n'), 0o644))
	for _, r := range results {
		t.Logf("%s: %s", r.Name, r.Verdict)
	}
}
