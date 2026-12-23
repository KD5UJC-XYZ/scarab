// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import xyz.kd5ujc.scarab.crypto.pq.PqKesScheme
import xyz.kd5ujc.scarab.crypto.pq.jvm.{FnDsaLeafSigner, KesLeaf, SumKes}
import xyz.kd5ujc.scarab.node.forge.PoolKeys

/** `--pq-crypto`: which implementation verifies the keys, signatures and VRF certificates of a
  * network whose post-quantum setting is on, and which a block producer proves its VRF certificates
  * with and its KES key with. Both answer as gouroboros 21e6ecb575 does; two implementations exist
  * so that each checks the other. No effect on a network whose setting is off.
  */
enum PqBackend:
  /** The library `SCARAB_PQSHIM` names (`native/pqshim`, gouroboros through Go): the default. */
  case Shim

  /** The JVM's own implementations (`crypto.pq.jvm.JvmVerifier`, `crypto.pq.jvm.JvmVrfKey`,
    * `crypto.pq.jvm.JvmKesKey`): the node loads no library, whether it forges or not. A prototype,
    * variable time, not for production use.
    */
  case Jvm

object PqBackend:
  /** `--pq-crypto`'s values. */
  val byName: Map[String, PqBackend] = Map("shim" -> Shim, "jvm" -> Jvm)

  /** Which implementation signs with a block producer's KES key of `scheme`: the one its leaf signs
    * with, whichever computes the tree above it, which over ML-DSA-44 is always the JVM's
    * (`crypto.pq.jvm.KesLeafSigner.MlDsa44`).
    */
  def signing(scheme: PqKesScheme, signer: PoolKeys.KesSigner): PqBackend = signer match
    case PoolKeys.KesSigner.Library(_) => Shim
    case PoolKeys.KesSigner.Jvm(_, leaf) =>
      SumKes.Construction.of(scheme).leaf match
        case KesLeaf.MlDsa44 => Jvm
        case KesLeaf.FnDsa512 =>
          leaf match
            case FnDsaLeafSigner.Library(_) => Shim
            case _: FnDsaLeafSigner.Jvm     => Jvm

  /** The value of `backend` for `--pq-crypto` and the log. */
  def name(backend: PqBackend): String = backend match
    case Shim => "shim"
    case Jvm  => "jvm"
