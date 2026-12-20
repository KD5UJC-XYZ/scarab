// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

/** `--pq-crypto`: which implementation verifies the keys, signatures and VRF certificates of a
  * network whose post-quantum setting is on, and which a block producer proves its VRF
  * certificates with. Both answer as gouroboros 21e6ecb575 does; two implementations exist so that
  * each checks the other. A block producer signs with the library whichever verifies. No effect on
  * a network whose setting is off.
  */
enum PqBackend:
  /** The library `SCARAB_PQSHIM` names (`native/pqshim`, gouroboros through Go): the default. */
  case Shim

  /** The JVM's own implementations (`crypto.pq.jvm.JvmVerifier`, `crypto.pq.jvm.JvmVrfKey`): a
    * node that does not forge loads no library. A prototype, variable time, not for production use.
    */
  case Jvm

object PqBackend:
  /** `--pq-crypto`'s values. */
  val byName: Map[String, PqBackend] = Map("shim" -> Shim, "jvm" -> Jvm)

  /** The value of `backend` for `--pq-crypto` and the log. */
  def name(backend: PqBackend): String = backend match
    case Shim => "shim"
    case Jvm  => "jvm"
