// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.crypto.pq

import xyz.kd5ujc.scarab.codec.Bytes

/** The seed of the LaV public setup every VRF key of a network shares, 32 bytes (`VRFSeed`,
  * gouroboros 21e6ecb575 `pqcrypto/config.go:44-46`; `VRFSeedSize`, `pqcrypto/vrf.go:23-24`).
  */
opaque type VrfParamsSeed = Bytes

object VrfParamsSeed:
  val Size: Int = 32

  def fromBytes(bytes: Bytes): Option[VrfParamsSeed] = Option.when(bytes.size == Size)(bytes)

  extension (seed: VrfParamsSeed) def bytes: Bytes = seed

/** A network's post-quantum setting, the gate of Dingo's prototype (`Config`, gouroboros 21e6ecb575
  * `pqcrypto/config.go:39-62`). [[Enabled]]: keys, signatures and VRF certificates are
  * [[PqObject]]s and classical ones are refused (`ErrLegacyRejected`, `config.go:31-35`);
  * [[Disabled]]: objects are refused (`ErrNotEnabled`, `config.go:25-29`).
  *
  * An enabled network signs headers with the KES scheme it names (`KESAlgorithm`,
  * `config.go:71-76`) and carries its operational certificates as [[PqOpCerts]] says; here it votes
  * with BLS keys: the settings this value has no field for are refused where the genesis is read.
  */
enum PqCrypto:
  case Disabled
  case Enabled(vrfParamsSeed: VrfParamsSeed, kes: PqKesScheme, opCerts: PqOpCerts)

/** How the headers of a post-quantum network carry the operational certificate (`OpCertReuse`,
  * gouroboros 21e6ecb575 `pqcrypto/config.go:53-57, 84-88`). A header in the other form is refused
  * (`ErrOpCertReuseForm`, `ledger/verify_opcert.go:57-85`).
  */
enum PqOpCerts:
  /** Every header holds the cold key in the issuer position and the certificate with its signature.
    */
  case InEveryHeader

  /** Operational certificate reuse: the issuer position holds the pool's key hash, and the
    * certificate's fourth item the cold key and signature only where the header introduces the
    * certificate; a header that reuses one holds neither.
    */
  case Reused

/** The KES scheme of a post-quantum network's headers: the algorithm its KES signature objects name
  * (`Config.KES`, gouroboros 21e6ecb575 `pqcrypto/config.go:48-51`; `KESSchemeOf`,
  * `pqcrypto/kes.go:26-35`). A header signed with another scheme is refused
  * (`verifyKesComponentsPQ`, `ledger/verify_kes.go:191-198`). The two over an ML-DSA-44 leaf are
  * gouroboros 30d54e0c51e9's (v0.227.4, `kes/leaf.go:38-59`), which Dingo 8fcc6221c's genesis
  * selects (`config/cardano/pq.go:40-67`).
  */
enum PqKesScheme(val algorithm: PqAlgorithm):
  /** Sum6KES over FN-DSA-512, a signature of 2780 bytes. */
  case Sum6FnDsa512 extends PqKesScheme(PqAlgorithm.Sum6KesFnDsa512)

  /** The hashed compact Sum6KES over FN-DSA-512, a signature of 1755 bytes. */
  case HashedCompactSum6FnDsa512 extends PqKesScheme(PqAlgorithm.HashedCompactSum6KesFnDsa512)

  /** Sum6KES over ML-DSA-44, a signature of 5364 bytes. */
  case Sum6MlDsa44 extends PqKesScheme(PqAlgorithm.Sum6KesMlDsa44)

  /** The hashed compact Sum6KES over ML-DSA-44, a signature of 3924 bytes. */
  case HashedCompactSum6MlDsa44 extends PqKesScheme(PqAlgorithm.HashedCompactSum6KesMlDsa44)
