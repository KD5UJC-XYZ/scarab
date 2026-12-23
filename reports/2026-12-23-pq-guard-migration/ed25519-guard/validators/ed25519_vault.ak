//// Ed25519 vault for the guard-migration demo (ours, not IOG's). It is
//// IOG's validators/slhdsa_fips_vault.ak (cardano-pq-explorations 87cfed6d)
//// with the signature check swapped: the redeemer is a raw 64-byte Ed25519
//// signature over the SHA-256 digest of the same versioned spend intent,
//// checked by the verifyEd25519Signature builtin.

use aiken/crypto.{verify_ed25519_signature}
use cardano/transaction.{OutputReference, Transaction}
use classical_intent

validator vault(network: ByteArray, pk: ByteArray) {
  spend(
    _datum: Option<Data>,
    redeemer: ByteArray,
    own_ref: OutputReference,
    self: Transaction,
  ) {
    let vault_hash = classical_intent.supported(own_ref, self)
    let message = classical_intent.digest(network, vault_hash, own_ref, self)
    verify_ed25519_signature(pk, message, redeemer)
  }

  else(_) {
    fail
  }
}
