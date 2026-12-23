// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.crypto.pq.jvm

import cats.effect.Sync
import java.util.concurrent.atomic.LongAdder
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.pq.PqAlgorithm

/** What the JVM's post-quantum cryptography counts its calls by: the operations of the library of
  * `native/pqshim` that it implements, a verification of a signature object by the scheme its key
  * object names as the library's `verifyOp` names it, a KES key read from its file, signing and
  * evolved one period ([[JvmKesKey]]), and the output of a LaV key computed without its proof,
  * which the library has not.
  */
enum JvmOperation:
  case VerifyMlDsa44, VerifyFnDsa512, VerifyOther, KesVerify, KesKeyRoot, KesKeySign,
    KesKeyUpdate, VrfPublicKey, VrfOutput, VrfProve, VrfVerify

object JvmOperation:
  /** The operation of a verification under the key object `key`: by the scheme of its second and
    * third bytes, as the library reads them before it parses the object (`verifyOp`,
    * `native/pqshim/shim.go`), so a key too short to name one is `VerifyOther`.
    */
  def verifying(key: Bytes): JvmOperation =
    key.bigEndian(1, 2).fold(VerifyOther) {
      case id if id == PqAlgorithm.MlDsa44.id.toLong  => VerifyMlDsa44
      case id if id == PqAlgorithm.FnDsa512.id.toLong => VerifyFnDsa512
      case _                                          => VerifyOther
    }

/** The calls of each [[JvmOperation]] since the counter was made: the JVM's counterpart of the
  * library's counts (`PqShim.stats`).
  *
  * The counts are instance-local, made with the verifier of one network ([[JvmVerifier]]) inside
  * the effect that makes it, and mutable outside `Ref`: they are written from the verifications the
  * rules ask for synchronously, which have no effect type to thread a `Ref` through, as the
  * verification cache's counters are, and read through an effect. Counting changes no verdict.
  *
  * The library also measures the time of each call; the JVM's calls are not timed, since the rules
  * that make most of them have no `Clock` to read (EFF-6).
  */
final class JvmCalls private[jvm] ():
  private val counts = Vector.fill(JvmOperation.values.length)(new LongAdder)

  private[jvm] def record(operation: JvmOperation): Unit = counts(operation.ordinal).increment()

  /** The calls of every operation so far, in the order of [[JvmOperation]]. */
  def stats[F[_]: Sync]: F[Vector[(JvmOperation, Long)]] =
    Sync[F].delay(JvmOperation.values.toVector.map(op => (op, counts(op.ordinal).sum)))
