//// The message the in-script Ed25519 key of the native-signer guards signs (ours):
//// the projection of the Plutus V3 transaction info of the 2026-12-28 account
//// report (classical-account's account_intent), with this demo's own domain.
//// The redeemers, the datum map and the transaction id are left out: the
//// signature sits in a redeemer, and the body commits to the redeemers through
//// the script data hash. Body fields that the transaction info does not carry
//// are not signed either, among them the collateral inputs, the collateral
//// return and the auxiliary data hash. The required signers are signed
//// (extra_signatories), and so is the validity range.

use aiken/builtin.{serialise_data, sha2_256}
use cardano/transaction.{Transaction}

pub const domain = "hybrid-guard/ed25519/v1"

fn d(x: Data) -> Data {
  x
}

pub fn digest(network: ByteArray, tx: Transaction) -> ByteArray {
  let intent: List<Data> =
    [
      d(domain),
      d(network),
      d(tx.inputs),
      d(tx.reference_inputs),
      d(tx.outputs),
      d(tx.fee),
      d(tx.mint),
      d(tx.certificates),
      d(tx.withdrawals),
      d(tx.validity_range),
      d(tx.extra_signatories),
      d(tx.votes),
      d(tx.proposal_procedures),
      d(tx.current_treasury_amount),
      d(tx.treasury_donation),
    ]
  sha2_256(serialise_data(intent))
}
