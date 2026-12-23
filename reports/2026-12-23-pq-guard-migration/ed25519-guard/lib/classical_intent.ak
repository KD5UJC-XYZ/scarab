//// Copied from input-output-hk/cardano-pq-explorations at 87cfed6d
//// (experiments/hash-sigs-plutus/lib/vault_intent.ak, Apache-2.0); changed:
//// the domain constant only.
////
//// Versioned authorization for a single-input vault spend.
//// The redeemer, script-data hash and current transaction ID are excluded.
//// All fields below are reconstructed from the ledger's script context.

use aiken/builtin.{serialise_data, sha2_256}
use aiken/collection/list
use cardano/address.{Script, VerificationKey}
use cardano/assets
use cardano/transaction.{Output, OutputReference, Transaction, ValidityRange}

pub type SpendIntent {
  domain: ByteArray,
  network: ByteArray,
  vault: ByteArray,
  own_ref: OutputReference,
  inputs: List<OutputReference>,
  outputs: List<Output>,
  fee: Int,
  validity: ValidityRange,
}

pub fn digest(
  network: ByteArray,
  vault: ByteArray,
  own_ref: OutputReference,
  tx: Transaction,
) -> ByteArray {
  let intent =
    SpendIntent {
      domain: "classical-vault/ed25519/v1",
      network,
      vault,
      own_ref,
      inputs: list.map(tx.inputs, fn(input) { input.output_reference }),
      outputs: tx.outputs,
      fee: tx.fee,
      validity: tx.validity_range,
    }
  sha2_256(serialise_data(intent))
}

/// Exactly one script input; other normal inputs must be key-controlled.
/// No other ledger actions or reference inputs in this first version.
pub fn supported(own_ref: OutputReference, tx: Transaction) -> ByteArray {
  expect [own] =
    list.filter(
      tx.inputs,
      fn(input) {
        when input.output.address.payment_credential is {
          Script(_) -> True
          VerificationKey(_) -> False
        }
      },
    )
  expect own.output_reference == own_ref
  expect Script(vault) = own.output.address.payment_credential
  expect and {
      tx.reference_inputs == [],
      assets.is_zero(tx.mint),
      tx.certificates == [],
      tx.withdrawals == [],
      tx.votes == [],
      tx.proposal_procedures == [],
      tx.current_treasury_amount == None,
      tx.treasury_donation == None,
      tx.extra_signatories == [],
    }
  vault
}
