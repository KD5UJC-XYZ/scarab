// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.crypto.pq.jvm

import java.nio.ByteBuffer
import java.security.MessageDigest
import scala.annotation.tailrec
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.kes.KesSigningKey
import xyz.kd5ujc.scarab.crypto.pq.{PqKesKey, PqKesScheme, PqKind, PqObject}

/** The KES signing key of a pool on a post-quantum network computed on the JVM ([[SumKesSigning]])
  * over the leaf of the network's scheme: `signer` for FN-DSA-512, the JVM's ML-DSA-44 leaf
  * ([[KesLeafSigner.MlDsa44]]) for ML-DSA-44. From the same key file it is the key [[PqKesKey]] is
  * with the library, with the same root key and the same data at every period, the file it writes
  * back the same, and signature objects of the network's scheme (`KESSignObject`, gouroboros
  * 21e6ecb575 `pqcrypto/kes.go:63-75`) that either verifies. Its calls are counted with `calls`
  * under the names of the library's operations of the same work.
  *
  * The key evolves in place, erasing the data and the leaf key of the period it leaves, and
  * `forget` erases both; what [[SumKesSigning]] copies into immutable values is not erased. A
  * signature over FN-DSA-512 is randomised, so [[sign]] is no function; over ML-DSA-44 it is
  * deterministic. A prototype, variable time, not for production use.
  */
@SuppressWarnings(Array("org.wartremover.warts.Var"))
final class JvmKesKey private (
    calls: JvmCalls,
    val signer: FnDsaLeafSigner,
    made: SumKesSigning.Made
) extends KesSigningKey:
  import PqKesKey.Failure

  // FUN-2 (d): the key evolves by erasing the period it leaves and forget erases it; the key and
  // the flag are read and written under this monitor
  private var key = made
  private var forgotten = false

  def period: Int = synchronized(key.period)

  def periods: Int = PqKesKey.Periods

  /** The scheme of the key's data, which every period's key keeps. */
  val scheme: PqKesScheme = made.scheme

  val verificationKey: Bytes = made.root

  def toBytes: Bytes = synchronized(Bytes.fromArray(key.data))

  def sign(message: Bytes): Either[Failure, Bytes] = synchronized {
    if forgotten then Left(Failure.Forgotten)
    else
      calls.record(JvmOperation.KesKeySign)
      SumKesSigning.sign(signer, key, message).map(JvmKesKey.header(scheme) ++ _)
  }

  def evolveTo(target: BigInt): Either[Failure, Unit] = synchronized {
    @tailrec def step(): Either[Failure, Unit] =
      if target <= key.period then Right(())
      else
        calls.record(JvmOperation.KesKeyUpdate)
        SumKesSigning.evolved(signer, key) match
          case Left(failure) => Left(failure)
          case Right(next) =>
            key.erase()
            key = next
            step()
    if target < key.period || target >= PqKesKey.Periods then Left(Failure.PeriodOutOfRange(target))
    else if forgotten then Left(Failure.Forgotten)
    else step()
  }

  def copy: JvmKesKey = synchronized {
    val other = new JvmKesKey(calls, signer, key.copied)
    if forgotten then other.forget()
    other
  }

  def sameMaterial(other: KesSigningKey): Boolean = other match
    case that: JvmKesKey => scheme == that.scheme && MessageDigest.isEqual(digest, that.digest)
    case _               => false

  /** SHA-256 of the data, computed under the monitor: what [[sameMaterial]] compares. */
  private def digest: Array[Byte] = synchronized {
    MessageDigest.getInstance("SHA-256").digest(key.data)
  }

  def isForgotten: Boolean = synchronized(forgotten)

  def forget(): Unit = synchronized {
    key.erase()
    forgotten = true
  }

  /** The envelope of [[PqKesKey]], `[period, data]`. */
  private[scarab] def envelope[A](use: ByteBuffer => A): A = synchronized {
    PqKesKey.envelope(key.period, key.data)(use)
  }

object JvmKesKey:
  /** The key a file holds as `[period, data]`, if `data` is a key of the network's scheme: the
    * refusals of [[PqKesKey.stored]], the root key recomputed from `data` as the library does.
    * `data` is copied; its caller erases its own.
    */
  def stored(
      calls: JvmCalls,
      signer: FnDsaLeafSigner,
      scheme: PqKesScheme,
      period: BigInt,
      data: Array[Byte]
  ): Either[PqKesKey.Failure, JvmKesKey] =
    calls.record(JvmOperation.KesKeyRoot)
    SumKesSigning.stored(scheme, signer, period, data).map(new JvmKesKey(calls, signer, _))

  /** The period-0 key of a 32-byte seed, for the suites. */
  private[scarab] def generated(
      calls: JvmCalls,
      signer: FnDsaLeafSigner,
      scheme: PqKesScheme,
      seed: Bytes
  ): Either[PqKesKey.Failure, JvmKesKey] =
    SumKesSigning.generate(scheme, signer, seed).map(new JvmKesKey(calls, signer, _))

  /** The header of a signature object of `scheme` 's algorithm (`Encode`, gouroboros 21e6ecb575
    * `pqcrypto/object.go:171-181`): the version, the identifier big-endian and the kind.
    */
  private def header(scheme: PqKesScheme): Bytes =
    val id = scheme.algorithm.id
    Bytes.wrap(
      Array(
        PqObject.Version.toByte,
        (id >>> 8).toByte,
        id.toByte,
        PqKind.Signature.tag.toByte
      )
    )
