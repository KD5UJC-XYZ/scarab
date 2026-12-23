// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.crypto.pq

import cats.syntax.either.*
import java.security.MessageDigest
import java.util.Arrays
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.vrf.{Draft03Prover, VrfEvaluation, VrfSigningKey}

/** The VRF signing key of a pool on a post-quantum network: the 32-byte seed of a LaV proving key,
  * which is what Dingo's prototype stores (bursa 8421712 `pq.go:447-476`), and the key object the
  * network's public setup derives from it (`VRFParams.PublicKeyObject`, gouroboros 21e6ecb575
  * `pqcrypto/vrf.go:42-45`).
  *
  * The library has no evaluation without the proof (`VRFParams.Prove`, `:49-60`), so [[output]]
  * proves and keeps the output. The proof is randomised, so [[prove]] is no function.
  */
@SuppressWarnings(Array("org.wartremover.warts.Var"))
final class PqVrfKey private (network: PqShim.Network, seed: Array[Byte], val publicKey: Bytes)
    extends VrfSigningKey:
  import PqVrfKey.Failure

  // FUN-2 (d): forget zeroes the seed; the array and the flag are read and written under this
  // monitor
  private var forgotten = false

  def toBytes: Bytes = synchronized(Bytes.fromArray(seed))

  /** The proof is made outside the monitor, from a copy of the seed erased after it, so that
    * several proofs of one key run at once (the leader schedule's, over the processors).
    */
  def prove(alpha: Bytes): Either[Failure, Draft03Prover.Proved] =
    synchronized(Either.cond(!forgotten, seed.clone(), Failure.Forgotten)).flatMap { copy =>
      val proved = network
        .vrfProve(copy, alpha)
        .bimap(Failure.Library(_), (output, proof) => Draft03Prover.Proved(proof, output))
      Arrays.fill(copy, 0.toByte)
      proved
    }

  /** A LaV output comes only with its proof (`VRFParams.Prove`, `pqcrypto/vrf.go:49-60`): the one
    * proof serves both.
    */
  override def evaluation(alpha: Bytes): Either[Failure, VrfEvaluation] =
    prove(alpha).map(proved => VrfEvaluation(proved.output, () => Right(proved)))

  def output(alpha: Bytes): Either[Failure, Bytes] = prove(alpha).map(_.output)

  def sameKey(other: VrfSigningKey): Boolean = other match
    case key: PqVrfKey =>
      MessageDigest.isEqual(digest, key.digest) && !isForgotten && !key.isForgotten
    case _ => false

  private def digest: Array[Byte] = synchronized(MessageDigest.getInstance("SHA-256").digest(seed))

  def isForgotten: Boolean = synchronized(forgotten)

  def forget(): Unit = synchronized {
    Arrays.fill(seed, 0.toByte)
    forgotten = true
  }

object PqVrfKey:
  enum Failure:
    case Library(cause: PqShim.Failure)

    /** The JVM's prover (`crypto.pq.jvm.JvmVrfKey`) failed where the library returns an error. */
    case Jvm(cause: PqShim.Failure)

    /** The JVM's prover's random source threw while it drew a proof's 32 coins
      * (`SecureRandom.nextBytes`): that proof is not made.
      */
    case Entropy(cause: Throwable)
    case SeedLength(actual: Int)
    case Forgotten

  /** `pqVRFSigningType` (bursa 8421712 `pq.go:439`). */
  val EnvelopeType = "VrfSigningKeyPQ_lav128_EXPERIMENTAL"

  /** `pqcrypto.VRFSeedSize`. */
  val SeedBytes: Int = 32

  /** The key of a seed under the network's setup. `seed` is copied; its caller erases its own. */
  def fromSeed(network: PqShim.Network, seed: Array[Byte]): Either[Failure, PqVrfKey] =
    for
      _ <- Either.cond(seed.length == SeedBytes, (), Failure.SeedLength(seed.length))
      key <- network.vrfPublicKeyObject(seed).leftMap(Failure.Library(_))
    yield new PqVrfKey(network, seed.clone(), key)
