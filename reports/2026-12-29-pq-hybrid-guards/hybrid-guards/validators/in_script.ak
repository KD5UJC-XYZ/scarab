//// Hybrid vaults whose post-quantum check runs in the script (ours, built on
//// IOG's SLH-DSA-SHA2-128s verifier, lib/slhdsa/fips.ak of
//// cardano-pq-explorations 87cfed6d, Apache-2.0, unchanged). They need no
//// native post-quantum witness.
////
//// ed_slh: the Ed25519 key and the SLH-DSA key sign the same message, the
//// SHA-256 digest of IOG's versioned spend intent (hybrid_vault_intent, IOG's
//// vault_intent.ak with its own domain), and both signatures must verify: the
//// hybrid of #1371's Verify_H = Verify_EdDSA AND Verify_PQ over one message.
//// The redeemer is HybridSig { ed: 64 bytes, pq: 7,856 bytes }.
////
//// keyhash_slh: the shape that needs no in-script Ed25519 check where the
//// ledger accepts Ed25519 vkey witnesses (on mainnet, not on quantum-dingo):
//// the Ed25519 key is the transaction's one required signer, and the redeemer
//// is the SLH-DSA signature over the same intent. quantum-dingo refuses every
//// Ed25519 witness, so this one can only be evaluated off-chain there.

use aiken/crypto.{verify_ed25519_signature}
use cardano/transaction.{OutputReference, Transaction}
use hybrid_vault_intent as intent
use slhdsa/fips as slhdsa_fips

pub type HybridSig {
  ed: ByteArray,
  pq: ByteArray,
}

validator ed_slh(
  network: ByteArray,
  ed: ByteArray,
  pk_seed: ByteArray,
  pk_root: ByteArray,
) {
  spend(
    _datum: Option<Data>,
    redeemer: HybridSig,
    own_ref: OutputReference,
    self: Transaction,
  ) {
    let vault_hash = intent.supported(own_ref, self)
    let message = intent.digest(network, vault_hash, own_ref, self)
    and {
      verify_ed25519_signature(ed, message, redeemer.ed),
      slhdsa_fips.verify(message, #"", redeemer.pq, pk_seed, pk_root),
    }
  }

  else(_) {
    fail
  }
}

validator keyhash_slh(
  network: ByteArray,
  ed_hash: ByteArray,
  pk_seed: ByteArray,
  pk_root: ByteArray,
) {
  spend(
    _datum: Option<Data>,
    redeemer: ByteArray,
    own_ref: OutputReference,
    self: Transaction,
  ) {
    expect self.extra_signatories == [ed_hash]
    let vault_hash =
      intent.supported(own_ref, Transaction { ..self, extra_signatories: [] })
    let message = intent.digest(network, vault_hash, own_ref, self)
    slhdsa_fips.verify(message, #"", redeemer, pk_seed, pk_root)
  }

  else(_) {
    fail
  }
}
