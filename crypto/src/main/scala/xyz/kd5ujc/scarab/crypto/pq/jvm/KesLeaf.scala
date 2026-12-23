// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.crypto.pq.jvm

import org.bouncycastle.crypto.params.MLDSAParameters
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.pq.PqShim.Failure
import xyz.kd5ujc.scarab.crypto.pq.jvm.FnDsa512 as FnDsa

/** The one-period signature scheme at the bottom of a sum KES tree, on its verifying side:
  * gouroboros 21e6ecb575's `LeafScheme` (`kes/sum_leaf.go:27-47`), its key and signature sizes and
  * its `Verify`. A prototype, not for production use.
  */
enum KesLeaf(val keySize: Int, val signatureSize: Int):
  /** FN-DSA-512, gouroboros's `FNDSA512Leaf` (`kes/leaf.go:32-35`, `:128-130`): [[FnDsa512]]. */
  case FnDsa512 extends KesLeaf(FnDsa.KeySize, FnDsa.SignatureSize)

  /** ML-DSA-44 (FIPS 204), the leaf CIP-0213 proposes (its "Leaf and key generation"): a key of
    * 1312 bytes, a signature of 2420, verified as pure ML-DSA with the empty context, as Go's
    * `crypto/mldsa.Verify` with no options does and as the proposal's vectors verify: gouroboros
    * 30d54e0c51e9's `MLDSA44Leaf` (`kes/leaf.go:146-192`), which 21e6ecb575 does not have.
    */
  case MlDsa44 extends KesLeaf(MlDsa44Kes.KeySize, MlDsa44Kes.SignatureSize)

  /** Whether `signature` signs `message` under `key`; the sizes are the caller's to check. */
  def verify(key: Bytes, message: Bytes, signature: Bytes): Either[Failure, Boolean] = this match
    case FnDsa512 => Right(FnDsa.verify(key, message, signature))
    case MlDsa44  => Signatures.mlDsa(MLDSAParameters.ml_dsa_44)(key, message, signature)
