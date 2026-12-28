//// Guards that pair an Ed25519 key, checked in the script with the
//// verifyEd25519Signature builtin, with post-quantum keys that the ledger
//// checks as native vkey witnesses (ours). quantum-dingo refuses every
//// Ed25519 vkey witness, so the classical key can only be checked in a
//// script there. A post-quantum key takes part as a required signer: its
//// 28-byte key hash is in the body's required signers (V3 extra_signatories),
//// and the ledger requires a vkey witness whose key object hashes to it, over
//// the whole body. The script only looks for the hash in extra_signatories.
////
//// The redeemer is the Ed25519 signature over hybrid_intent.digest(network,
//// tx), or an empty byte string where the guard does not need it. Every
//// validator is a spending validator; any other purpose fails.

use aiken/collection/list
use aiken/crypto.{verify_ed25519_signature}
use aiken/interval.{Finite}
use cardano/transaction.{OutputReference, Transaction, ValidityRange}
use hybrid_intent

fn classical(network: ByteArray, ed: ByteArray, sig: ByteArray, tx: Transaction) {
  verify_ed25519_signature(ed, hybrid_intent.digest(network, tx), sig)
}

fn signed(tx: Transaction, h: ByteArray) -> Bool {
  list.has(tx.extra_signatories, h)
}

/// Every time in the range is before t: a finite upper bound u, with u < t if
/// the bound is inclusive and u <= t if it is exclusive. The ledger translates
/// a transaction's invalid-hereafter slot to an exclusive upper bound in Plutus
/// V3.
fn ends_by(r: ValidityRange, t: Int) -> Bool {
  when r.upper_bound.bound_type is {
    Finite(u) ->
      if r.upper_bound.is_inclusive {
        u < t
      } else {
        u <= t
      }
    _ -> False
  }
}

/// AND: the Ed25519 signature and the post-quantum key pq.
validator both(network: ByteArray, ed: ByteArray, pq: ByteArray) {
  spend(
    _datum: Option<Data>,
    sig: ByteArray,
    _own: OutputReference,
    self: Transaction,
  ) {
    signed(self, pq) && classical(network, ed, sig, self)
  }

  else(_) {
    fail
  }
}

/// OR: the post-quantum key pq, or else the Ed25519 signature.
validator either(network: ByteArray, ed: ByteArray, pq: ByteArray) {
  spend(
    _datum: Option<Data>,
    sig: ByteArray,
    _own: OutputReference,
    self: Transaction,
  ) {
    signed(self, pq) || classical(network, ed, sig, self)
  }

  else(_) {
    fail
  }
}

/// Two of three: any two of the Ed25519 key and the post-quantum keys pq_a
/// and pq_b. With both post-quantum keys the redeemer is not read.
validator two_of_three(
  network: ByteArray,
  ed: ByteArray,
  pq_a: ByteArray,
  pq_b: ByteArray,
) {
  spend(
    _datum: Option<Data>,
    sig: ByteArray,
    _own: OutputReference,
    self: Transaction,
  ) {
    let a = signed(self, pq_a)
    let b = signed(self, pq_b)
    if a && b {
      True
    } else if a || b {
      classical(network, ed, sig, self)
    } else {
      False
    }
  }

  else(_) {
    fail
  }
}

/// Sunset: the post-quantum key pq at any time; the Ed25519 signature alone
/// only in a transaction whose validity range ends by t (POSIX milliseconds).
validator sunset(network: ByteArray, ed: ByteArray, pq: ByteArray, t: Int) {
  spend(
    _datum: Option<Data>,
    sig: ByteArray,
    _own: OutputReference,
    self: Transaction,
  ) {
    signed(self, pq) || ends_by(self.validity_range, t) && classical(
      network,
      ed,
      sig,
      self,
    )
  }

  else(_) {
    fail
  }
}

/// Deferred enforcement: the Ed25519 signature always; the post-quantum key
/// pq as well, unless the transaction's validity range ends by t.
validator deferred(network: ByteArray, ed: ByteArray, pq: ByteArray, t: Int) {
  spend(
    _datum: Option<Data>,
    sig: ByteArray,
    _own: OutputReference,
    self: Transaction,
  ) {
    classical(network, ed, sig, self) && (
      ends_by(self.validity_range, t) || signed(self, pq)
    )
  }

  else(_) {
    fail
  }
}
