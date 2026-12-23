// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.crypto.pq

import cats.syntax.either.*
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.Arrays
import scala.annotation.tailrec
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.kes.KesSigningKey
import xyz.kd5ujc.scarab.crypto.pq.jvm.FnDsaLeafSigner
import xyz.kd5ujc.scarab.crypto.secret.KeyText

/** The KES signing key of a pool on a post-quantum network, as Dingo's prototype stores it: the
  * period and the secret key data of gouroboros 21e6ecb575's `kes.SumSecretKey`
  * (`kes/sum_leaf.go:95-110`), in either scheme. The data stays in this value; the library is given
  * a copy for each operation (`SumScheme.SecretKeyFromBytes`, `:602-630`) and keeps none.
  *
  * The key evolves in place (`SumScheme.Update`, `:448-477`), overwriting the data of the period it
  * leaves, and `forget` zeroes it. A signature is randomised (FN-DSA), so [[sign]] is no function.
  */
@SuppressWarnings(Array("org.wartremover.warts.Var"))
final class PqKesKey private (
    shim: PqShim,
    val scheme: PqKesScheme,
    root: Bytes,
    material: Array[Byte],
    start: Int
) extends KesSigningKey:
  import PqKesKey.Failure

  // FUN-2 (d): the key evolves in place and forget zeroes it; the array, the period and the flag
  // are read and written under this monitor
  private var current = start
  private var forgotten = false

  def period: Int = synchronized(current)

  def periods: Int = PqKesKey.Periods

  def verificationKey: Bytes = root

  def toBytes: Bytes = synchronized(Bytes.fromArray(material))

  def sign(message: Bytes): Either[Failure, Bytes] = synchronized {
    if forgotten then Left(Failure.Forgotten)
    else shim.kesKeySign(scheme, current, material, message).leftMap(Failure.Library(_))
  }

  def evolveTo(target: BigInt): Either[Failure, Unit] = synchronized {
    @tailrec def step(): Either[Failure, Unit] =
      if target <= current then Right(())
      else
        shim.kesKeyUpdate(scheme, current, material) match
          case Left(failure) => Left(Failure.Library(failure))
          case Right(next) =>
            System.arraycopy(next, 0, material, 0, material.length)
            Arrays.fill(next, 0.toByte)
            current += 1
            step()
    if target < current || target >= PqKesKey.Periods then Left(Failure.PeriodOutOfRange(target))
    else if forgotten then Left(Failure.Forgotten)
    else step()
  }

  def copy: PqKesKey = synchronized {
    val other = new PqKesKey(shim, scheme, root, material.clone(), current)
    if forgotten then other.forget()
    other
  }

  def sameMaterial(other: KesSigningKey): Boolean = other match
    case key: PqKesKey => scheme == key.scheme && MessageDigest.isEqual(digest, key.digest)
    case _             => false

  /** SHA-256 of the data, computed under the monitor: what [[sameMaterial]] compares. */
  private def digest: Array[Byte] = synchronized {
    MessageDigest.getInstance("SHA-256").digest(material)
  }

  def isForgotten: Boolean = synchronized(forgotten)

  def forget(): Unit = synchronized {
    Arrays.fill(material, 0.toByte)
    forgotten = true
  }

  /** The envelope bursa 8421712 writes (`PQKESSigningKeyFile`, `pq.go:550-572`): the CBOR array
    * `[period, data]`.
    */
  private[scarab] def envelope[A](use: ByteBuffer => A): A = synchronized {
    PqKesKey.envelope(current, material)(use)
  }

object PqKesKey:
  enum Failure:
    /** The library gave no result: for a key file's data, `Malformed` is data that is no key of the
      * network's scheme.
      */
    case Library(cause: PqShim.Failure)

    /** Data of another size than the network's scheme has: the other scheme's key, or none. */
    case KeyLength(actual: Int, expected: Int)
    case PeriodOutOfRange(period: BigInt)
    case Forgotten

    /** The JVM's leaf ([[FnDsaLeafSigner.Jvm]]) made no key or no signature. */
    case Jvm(cause: FnDsaLeafSigner.Refusal)

    /** Bouncy Castle's ML-DSA-44, the JVM's ML-DSA-44 leaf (`KesLeafSigner.MlDsa44`), threw: a
      * defect, for a leaf that makes a key of any 32-byte seed and signs every message.
      */
    case MlDsaLeaf(cause: Throwable)

  /** `SumScheme.MaxPeriod` of depth 6 (`kes/sum_leaf.go:215-217`). */
  val Periods: Int = 64

  /** `pqKESSigningType` (bursa 8421712 `pq.go:441`): one type for every scheme, also in bursa
    * 83c39ea122db, which reads the data of any of the four schemes' sizes (`pq.go:541-545,
    * 598-611`) and leaves the scheme to the network's setting.
    */
  val EnvelopeType = "KesSigningKeyPQ_sum6kes_fndsa512_EXPERIMENTAL"
  private val EnvelopeDescription = "KES Signing Key (post-quantum, experimental)"

  /** The text of the key file of the data `material` at `period`, of either scheme, in the envelope
    * bursa 8421712 writes (`PQKESSigningKeyFile`, `pq.go:550-572`): the CBOR array
    * `[period, data]`.
    */
  private[pq] def envelope[A](period: Int, material: Array[Byte])(use: ByteBuffer => A): A =
    val lead =
      if period < 24 then Array(0x82.toByte, period.toByte)
      else Array(0x82.toByte, 0x18.toByte, period.toByte)
    KeyText.writtenAfter(
      EnvelopeType,
      EnvelopeDescription,
      lead,
      material.length,
      s =>
        val payload = s.buffer(material.length)
        System.arraycopy(material, 0, s.array(payload), 0, material.length)
        payload
    )(use)

  /** `SumScheme.SecretKeySize` (`kes/sum_leaf.go:196-212`): a 32-byte seed, and per level a seed
    * and two child keys, which are the leaf keys at the lowest level of the plain scheme (897 bytes
    * for FN-DSA-512, 1312 for ML-DSA-44) and 32-byte hashes everywhere else, so that the data of
    * the two hashed schemes are of one size.
    */
  def keyBytes(scheme: PqKesScheme): Int = scheme match
    case PqKesScheme.Sum6FnDsa512                                                     => 2338
    case PqKesScheme.Sum6MlDsa44                                                      => 3168
    case PqKesScheme.HashedCompactSum6FnDsa512 | PqKesScheme.HashedCompactSum6MlDsa44 => 608

  /** The key a file holds as `[period, data]`, if `data` is a key of the network's scheme: the
    * period, then the data's size, refused in the order `SecretKeyFromBytes` refuses them
    * (`kes/sum_leaf.go:606-619`), and the library recomputes its root key from the data. `data` is
    * copied; its caller erases its own.
    */
  def stored(
      network: PqShim.Network,
      scheme: PqKesScheme,
      period: BigInt,
      data: Array[Byte]
  ): Either[Failure, PqKesKey] =
    for
      at <- Either.cond(
        period >= 0 && period < Periods,
        period.toInt,
        Failure.PeriodOutOfRange(period)
      )
      _ <- Either.cond(
        data.length == keyBytes(scheme),
        (),
        Failure.KeyLength(data.length, keyBytes(scheme))
      )
      root <- network.shim.kesKeyRoot(scheme, at, data).leftMap(Failure.Library(_))
    yield new PqKesKey(network.shim, scheme, root, data.clone(), at)

  /** The period-0 key of a 32-byte seed, for the suites. */
  private[scarab] def generated(
      network: PqShim.Network,
      scheme: PqKesScheme,
      seed: Bytes
  ): Either[Failure, PqKesKey] =
    network.shim
      .kesKeyGenerate(scheme, seed)
      .leftMap(Failure.Library(_))
      .flatMap(data => stored(network, scheme, 0, data.toArray))
