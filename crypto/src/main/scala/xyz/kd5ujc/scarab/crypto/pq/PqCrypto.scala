// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.crypto.pq

import xyz.kd5ujc.scarab.codec.Bytes

/** The seed of the LaV public setup every VRF key of a network shares, 32 bytes (`VRFSeed`,
  * gouroboros ab1345fcdf `pqcrypto/config.go:44-46`; `VRFSeedSize`, `pqcrypto/vrf.go:23-24`).
  */
opaque type VrfParamsSeed = Bytes

object VrfParamsSeed:
  val Size: Int = 32

  def fromBytes(bytes: Bytes): Option[VrfParamsSeed] = Option.when(bytes.size == Size)(bytes)

  extension (seed: VrfParamsSeed) def bytes: Bytes = seed

/** A network's post-quantum setting, the gate of Dingo's prototype (`Config`, gouroboros ab1345fcdf
  * `pqcrypto/config.go:39-62`). [[Enabled]]: keys, signatures and VRF certificates are
  * [[PqObject]]s and classical ones are refused (`ErrLegacyRejected`, `config.go:31-35`);
  * [[Disabled]]: objects are refused (`ErrNotEnabled`, `config.go:25-29`).
  *
  * An enabled network here signs headers with Sum6KES over FN-DSA-512 (`KESAlgorithm`,
  * `config.go:71-76`), carries the whole operational certificate in every header and votes with BLS
  * keys: the settings this value has no field for are refused where the genesis is read.
  */
enum PqCrypto:
  case Disabled
  case Enabled(vrfParamsSeed: VrfParamsSeed)
