// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.crypto.pq.jvm

import cats.syntax.either.*
import java.security.{MessageDigest, SecureRandom}
import java.util.Arrays
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.pq.PqVrfKey
import xyz.kd5ujc.scarab.crypto.vrf.{Draft03Prover, VrfSigningKey}

/** The VRF signing key of a pool on a post-quantum network, evaluated and proved on the JVM
  * ([[LavProver]]) with the setup of `jvm` 's network: the key [[PqVrfKey]] is with the library,
  * from the same 32-byte seed, with the same key object and the same outputs.
  *
  * Its output is computed without a proof, so the leader schedule decides a slot it does not lead
  * at the cost of the output alone, and only a won slot is proved (`Leadership.decide`). The
  * library has no output without the proof (`VRFParams.Prove`, gouroboros 21e6ecb575
  * `pqcrypto/vrf.go:53-66`), whose value is the output this computes (`core/lav.go:163-169`).
  *
  * A proof draws its 32 coins from a `SecureRandom` of the key's, as the library's draws them from
  * `crypto/rand` (`ProveWithRand`, `internal/lav/lav.go:101-110`): randomised, so [[prove]] is no
  * function, and the forger asks for it inside its effect as it asks the library's key. A draw that
  * throws is [[PqVrfKey.Failure.Entropy]] of that proof.
  *
  * Variable time and not audited, as [[LavProver]] is: a prototype, not for production use. The
  * proving key's secret polynomials, and the copy of the seed they are derived from, are held in
  * values nothing erases; [[forget]] erases the key's own seed and drops the polynomials.
  */
@SuppressWarnings(Array("org.wartremover.warts.Var"))
final class JvmVrfKey private (
    jvm: JvmVerifier,
    seed: Array[Byte],
    made: LavProver.ProvingKey,
    val publicKey: Bytes,
    random: SecureRandom
) extends VrfSigningKey:
  import PqVrfKey.Failure

  // FUN-2 (d): forget zeroes the seed and drops the proving key; the array and the reference are
  // read and written under this monitor
  private var key: Option[LavProver.ProvingKey] = Some(made)

  private def held: Either[Failure, LavProver.ProvingKey] =
    synchronized(key.toRight(Failure.Forgotten))

  def toBytes: Bytes = synchronized(Bytes.fromArray(seed))

  def output(alpha: Bytes): Either[Failure, Bytes] =
    held.map { k =>
      jvm.calls.record(JvmOperation.VrfOutput)
      LavProver.outputBytes(LavProver.evaluate(k, alpha))
    }

  def prove(alpha: Bytes): Either[Failure, Draft03Prover.Proved] =
    held.flatMap { k =>
      jvm.calls.record(JvmOperation.VrfProve)
      coins.flatMap(
        LavProver
          .vrfProveKey(jvm.params, k, alpha, _)
          .bimap(Failure.Jvm(_), (output, proof) => Draft03Prover.Proved(proof, output))
      )
    }

  /** A proof's 32 coins from the key's `SecureRandom`, or [[Failure.Entropy]] where it throws. */
  private def coins: Either[Failure, Bytes] =
    Either
      .catchNonFatal {
        val drawn = new Array[Byte](LavProver.SeedSize)
        random.nextBytes(drawn)
        Bytes.wrap(drawn)
      }
      .leftMap(Failure.Entropy(_))

  def sameKey(other: VrfSigningKey): Boolean = other match
    case that: JvmVrfKey =>
      MessageDigest.isEqual(digest, that.digest) && !isForgotten && !that.isForgotten
    case _ => false

  private def digest: Array[Byte] = synchronized(MessageDigest.getInstance("SHA-256").digest(seed))

  def isForgotten: Boolean = synchronized(key.isEmpty)

  def forget(): Unit = synchronized {
    Arrays.fill(seed, 0.toByte)
    key = None
  }

object JvmVrfKey:
  /** The key of a seed under the setup of `jvm` 's network: [[PqVrfKey.fromSeed]]'s refusals, the
    * key object [[LavProver.publicKeyObject]] makes. `seed` is copied; its caller erases its own.
    */
  def fromSeed(jvm: JvmVerifier, seed: Array[Byte]): Either[PqVrfKey.Failure, JvmVrfKey] =
    drawingFrom(jvm, seed, new SecureRandom)

  /** [[fromSeed]], the key drawing its proofs' coins from `random`: for the suites. */
  private[jvm] def drawingFrom(
      jvm: JvmVerifier,
      seed: Array[Byte],
      random: SecureRandom
  ): Either[PqVrfKey.Failure, JvmVrfKey] =
    val copy = Bytes.fromArray(seed)
    for
      _ <- Either.cond(
        seed.length == PqVrfKey.SeedBytes,
        (),
        PqVrfKey.Failure.SeedLength(seed.length)
      )
      made <- LavProver
        .provingKey(jvm.params, copy)
        .toRight(PqVrfKey.Failure.SeedLength(seed.length))
      key <- LavProver.keyObject(made).leftMap(PqVrfKey.Failure.Jvm(_))
      _ = jvm.calls.record(JvmOperation.VrfPublicKey)
    yield new JvmVrfKey(jvm, seed.clone(), made, key, random)
