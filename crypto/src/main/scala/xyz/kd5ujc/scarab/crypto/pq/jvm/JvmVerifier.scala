// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.crypto.pq.jvm

import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.pq.{PqShim, PqVerifier, VrfParamsSeed}

/** The verifications the rules ask for ([[PqVerifier]]) computed on the JVM, with the VRF setup of
  * one network: [[Signatures]] for keys, signatures and KES signatures, [[Lav]] for VRF
  * certificates. It answers as the library of `native/pqshim` does (`PqShim.Network`), except that
  * a signature whose compressed data runs past the buffer is refused where the library gives no
  * verdict, which that network verifier refuses too. A prototype, not for production use.
  */
final class JvmVerifier private (params: Lav.Params) extends PqVerifier:
  def verifyObject(key: Bytes, message: Bytes, signature: Bytes): Either[PqShim.Failure, Boolean] =
    Signatures.verifyObject(key, message, signature)

  def kesVerifyObject(
      root: Bytes,
      period: Long,
      message: Bytes,
      signature: Bytes
  ): Either[PqShim.Failure, Boolean] =
    Signatures.kesVerifyObject(root, period, message, signature)

  def vrfVerify(
      key: Bytes,
      message: Bytes,
      output: Bytes,
      proof: Bytes
  ): Either[PqShim.Failure, Boolean] =
    Lav.vrfVerify(params)(key, message, output, proof)

object JvmVerifier:
  /** The verifier of the network whose genesis fixes `setup`, its LaV setup expanded once. */
  def apply(setup: VrfParamsSeed): JvmVerifier = new JvmVerifier(Lav.Params.expand(setup))
