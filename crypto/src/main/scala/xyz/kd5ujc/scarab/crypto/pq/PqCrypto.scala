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
  * `config.go:71-76`), carries its operational certificates as [[PqOpCerts]] says and opens the
  * Plutus builtins [[PqPlutusBuiltins]] says; here it votes with BLS keys: the settings this value
  * has no field for are refused where the genesis is read.
  */
enum PqCrypto:
  case Disabled
  case Enabled(
      vrfParamsSeed: VrfParamsSeed,
      kes: PqKesScheme,
      opCerts: PqOpCerts,
      plutusBuiltins: PqPlutusBuiltins
  )

  /** The Plutus builtins of the network: those [[Enabled]] names, and on a network whose setting is
    * off the reference's alone (`PlutusBuiltinsActive`, gouroboros bf8e7766
    * `pqcrypto/config.go:98-102`).
    */
  def scriptBuiltins: PqPlutusBuiltins = this match
    case Disabled    => PqPlutusBuiltins.Closed
    case on: Enabled => on.plutusBuiltins

/** Whether the Plutus scripts of a post-quantum network may use the two prototype builtins of
  * CIP-0206, `verifyMlDsaSignature` and `verifySlhDsaSignature` (`PlutusBuiltins`, gouroboros
  * bf8e7766 `pqcrypto/config.go:59-65`, read from the Shelley genesis's `pqCrypto.plutusBuiltins`
  * by dingo 679bebd `config/cardano/pq.go:38-41, 130`). No plutus release and no protocol version
  * has them, so they exist only where the network opens them, and every node of it must agree: the
  * switch decides which scripts are well formed. A Deviation of the pq-prototype branch, with no
  * reference but Dingo's and plutigo's.
  */
enum PqPlutusBuiltins derives CanEqual:
  /** The reference's builtins only, as on every other network. */
  case Closed

  /** The two builtins are open to PlutusV3 and PlutusV4 scripts at every protocol version (plutigo
    * 5a9a468 `builtin/availability.go:335-342`).
    */
  case Cip0206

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
