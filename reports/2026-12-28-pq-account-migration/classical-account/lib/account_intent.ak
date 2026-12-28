//// The message a classical account key signs: a projection of the Plutus V3
//// transaction info, in TxInfo order, without the redeemers, the datum map
//// and the transaction id. The signature sits in a redeemer, and the body
//// commits to the redeemers through the script data hash, so neither the
//// redeemers nor the id can be signed here. The datum map is left out by
//// choice; inline datums are part of the signed outputs. Body fields that
//// the transaction info does not carry are not signed either, among them the
//// collateral inputs, the collateral return and the auxiliary data hash.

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
