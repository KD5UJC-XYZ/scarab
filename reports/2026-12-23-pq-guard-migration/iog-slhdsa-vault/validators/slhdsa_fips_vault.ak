//// Experimental SLH-DSA-SHA2-128s vault. Signs the SHA-256 digest of a
//// versioned spending instruction, not the circular current transaction ID.
//// The immutable network domain separates deployments on different chains.

use cardano/transaction.{OutputReference, Transaction}
use slhdsa/fips as slhdsa_fips
use vault_intent

validator vault(network: ByteArray, pk_seed: ByteArray, pk_root: ByteArray) {
  spend(
    _datum: Option<Data>,
    redeemer: ByteArray,
    own_ref: OutputReference,
    self: Transaction,
  ) {
    let vault_hash = vault_intent.supported(own_ref, self)
    let message = vault_intent.digest(network, vault_hash, own_ref, self)
    slhdsa_fips.verify(message, #"", redeemer, pk_seed, pk_root)
  }

  else(_) {
    fail
  }
}
