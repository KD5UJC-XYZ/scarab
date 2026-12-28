//// The message a classical account key signs: every field of the Plutus V3
//// transaction info except the redeemers, the datums and the transaction id.
//// The signature sits in a redeemer and the body hashes the redeemers, so it
//// cannot cover those three. The fields are kept in the order of the V3
//// TxInfo, as the ledger gives them.

use aiken/builtin.{serialise_data, sha2_256}
use cardano/transaction.{Transaction}

pub const domain = "classical-account/ed25519/v1"

fn d(x: Data) -> Data {
  x
}

pub fn digest(network: ByteArray, tx: Transaction) -> ByteArray {
  let intent: List<Data> =
    [
      d(domain), d(network), d(tx.inputs), d(tx.reference_inputs),
      d(tx.outputs), d(tx.fee), d(tx.mint), d(tx.certificates),
      d(tx.withdrawals), d(tx.validity_range), d(tx.extra_signatories),
      d(tx.votes), d(tx.proposal_procedures), d(tx.current_treasury_amount),
      d(tx.treasury_donation),
    ]
  sha2_256(serialise_data(intent))
}
