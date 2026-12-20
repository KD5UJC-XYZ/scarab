// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.crypto.pq

import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.pq.jvm.FnDsa512

/** The inputs [[PqShim.Network]] answers itself, before the library: an FN-DSA-512 signature whose
  * compressed data runs past the buffer is refused, as a decoder must refuse it
  * ([[FnDsa512.compressedRunsPastEnd]]), where the library gives no verdict on it. Only where the
  * library would decode that signature: objects it refuses as malformed are still its to refuse.
  */
private[pq] object ShimInputs:
  /** A key and a signature object of FN-DSA-512 whose signature runs past the buffer
    * (`VerifyObject`, gouroboros 21e6ecb575 `pqcrypto/sign.go:92-109`, reaches the scheme only for
    * two such objects).
    */
  def signatureRunsPastEnd(key: Bytes, signature: Bytes): Boolean =
    (for
      k <- PqObject.parseAs(key, PqKind.PublicKey).toOption
      s <- PqObject.parseAs(signature, PqKind.Signature).toOption
    yield k.algorithm == PqAlgorithm.FnDsa512 && s.algorithm == PqAlgorithm.FnDsa512 &&
      FnDsa512.compressedRunsPastEnd(s.body)).contains(true)

  /** A KES signature object whose leaf signature, its first bytes in both forms
    * (`sum_leaf.go:520-561`), runs past the buffer.
    */
  def kesLeafRunsPastEnd(signature: Bytes): Boolean =
    PqObject
      .kesSignature(signature)
      .exists(s => FnDsa512.compressedRunsPastEnd(s.body.take(FnDsa512.SignatureSize)))
