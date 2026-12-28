//// Classical (Ed25519) account guard for the account migration demo (ours).
//// quantum-dingo refuses Ed25519 key witnesses, so a classical account is
//// modelled as Plutus V3 script credentials: one applied copy of this
//// validator per Ed25519 key. Its hash stands where the key hash would:
//// payment credential, stake credential, DRep credential or committee cold
//// credential. Every purpose asks the same thing: the redeemer is a 64-byte
//// Ed25519 signature by pk over account_intent.digest(network, tx), a
//// projection of the V3 transaction info (see account_intent). It signs less
//// than a vkey witness, which signs the whole transaction body.

use aiken/crypto.{verify_ed25519_signature}
use account_intent
use cardano/address.{Credential}
use cardano/certificate.{Certificate}
use cardano/governance.{Voter}
use cardano/transaction.{OutputReference, Transaction}

validator account(network: ByteArray, pk: ByteArray) {
  spend(
    _datum: Option<Data>,
    sig: ByteArray,
    _own: OutputReference,
    self: Transaction,
  ) {
    verify_ed25519_signature(pk, account_intent.digest(network, self), sig)
  }

  withdraw(sig: ByteArray, _account: Credential, self: Transaction) {
    verify_ed25519_signature(pk, account_intent.digest(network, self), sig)
  }

  publish(sig: ByteArray, _certificate: Certificate, self: Transaction) {
    verify_ed25519_signature(pk, account_intent.digest(network, self), sig)
  }

  vote(sig: ByteArray, _voter: Voter, self: Transaction) {
    verify_ed25519_signature(pk, account_intent.digest(network, self), sig)
  }

  else(_) {
    fail
  }
}
