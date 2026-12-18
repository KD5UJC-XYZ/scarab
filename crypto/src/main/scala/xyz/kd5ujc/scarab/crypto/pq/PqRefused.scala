// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.crypto.pq

/** Why a key, signature or VRF certificate is refused on a network whose post-quantum setting is
  * [[PqCrypto.Enabled]], short of a verifier's "no".
  */
enum PqRefused derives CanEqual:
  /** Not the object the network requires: a classical value, or an object of another role
    * (`ErrLegacyRejected`, gouroboros 21e6ecb575 `pqcrypto/config.go:31-35`).
    */
  case NotTheObject

  /** `pqcrypto` returned an error for objects that parse: a key and a signature or proof of
    * different schemes, or an encoding its verifier refuses (`ErrMalformed`).
    */
  case Malformed

  /** The verifier's answer is no. */
  case Rejected
