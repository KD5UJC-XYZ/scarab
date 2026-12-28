//// Probe for the migration demo (ours): an output locked here is spent only
//// by a transaction whose required signers, as a Plutus V3 script sees them
//// (extra_signatories), include the 28-byte key hash h. The ledger checks
//// that each required signer has a witness; the script checks the list.

use aiken/collection/list
use cardano/transaction.{OutputReference, Transaction}

validator signed_by(h: ByteArray) {
  spend(
    _datum: Option<Data>,
    _redeemer: Data,
    _own: OutputReference,
    self: Transaction,
  ) {
    list.has(self.extra_signatories, h)
  }

  else(_) {
    fail
  }
}
