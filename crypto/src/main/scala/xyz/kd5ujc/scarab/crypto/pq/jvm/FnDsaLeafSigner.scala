// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.crypto.pq.jvm

import cats.effect.kernel.Sync
import cats.syntax.either.*
import java.security.SecureRandom
import java.util.Arrays
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.pq.{PqAlgorithm, PqKesKey, PqKind, PqObject, PqShim}

/** The signing side of the FN-DSA-512 leaf of the network's KES schemes, gouroboros 21e6ecb575's
  * `fndsaLeaf` (`kes/leaf.go:70-126`): the leaf key of a 32-byte seed (`PublicKey`, `:91-95`), the
  * key the active leaf holds, derived once when the leaf becomes active (`ExpandKey`, `:118-121`,
  * the `keyExpander` of `kes/sum_leaf.go:49-59`), and a signature with it (`SignExpanded`,
  * `:123-126`: `fndsa.Sign` with a fresh random source, the empty context and the raw message), of
  * 666 bytes. Its verifying side is [[KesLeaf.FnDsa512]]; [[SumKesSigning]] builds the tree on it.
  *
  * Which implementation signs is the type of the value, [[FnDsaLeafSigner.Jvm]] or
  * [[FnDsaLeafSigner.Library]]: a block producer's log says which, whatever computes the tree above
  * it.
  */
sealed trait FnDsaLeafSigner:
  /** The 897-byte verifying key of the leaf of `seed`; `seed` is the caller's, which it erases. */
  def publicKey(seed: Array[Byte]): Either[PqKesKey.Failure, Bytes]

  /** The key of the leaf of `seed`, for the period it is active in; `seed` is the caller's. */
  def expand(seed: Array[Byte]): Either[PqKesKey.Failure, FnDsaLeafSigner.Expanded]

  /** `message` signed with the leaf key `key`: randomised, 666 bytes. */
  def sign(key: FnDsaLeafSigner.Expanded, message: Bytes): Either[PqKesKey.Failure, Bytes]

object FnDsaLeafSigner:
  /** A leaf's key, made by [[FnDsaLeafSigner.expand]]: what its signer signs with, a copy this
    * value owns and [[erase]] zeroes, and the leaf's verifying key.
    */
  final class Expanded private[jvm] (private[jvm] val signing: Array[Byte], val verifying: Bytes):
    private[jvm] def copied: Expanded = new Expanded(signing.clone(), verifying)
    private[jvm] def erase(): Unit = Arrays.fill(signing, 0.toByte)

  /** Why the JVM's leaf has no key or no signature. */
  enum Refusal derives CanEqual:
    case Keygen(cause: FnDsaKeygen.Refusal)
    case Sign(cause: FnDsaSign.Refusal)

    /** The random source threw while it drew a signature's 40 bytes (`SecureRandom.nextBytes`):
      * that signature is not made.
      */
    case Entropy(cause: Throwable)

  /** The JVM's leaf: the key of a seed from [[FnDsaKeygen]], go-fn-dsa's key pair byte for byte, of
    * which it keeps the 1,345-byte signing key while the leaf is active, and a signature from
    * [[FnDsaSign]] with the empty context and 40 bytes of entropy drawn from `random` for each
    * signature, as the reference's leaf reads them from the OS's random source; a draw that throws
    * is [[Refusal.Entropy]] of that signature. The signing key is decoded again for each signature,
    * as `fndsa.Sign` decodes it. Variable time, as both are.
    *
    * What is erased: the signing key the leaf keeps, in the one array key generation wrote it into
    * ([[Expanded.erase]]), and the signing key of a pair made only for its verifying key
    * ([[publicKey]]), as the reference's `PublicKey` wipes it (`kes/leaf.go:91-95`). The seed is
    * read in place, not copied. What is not: key generation's own arrays
    * ([[FnDsaKeygen.fromSeed]]), and, for each signature, the 40 bytes of entropy, the key's
    * decoded polynomials and the sampler's seed and stream, which [[FnDsaSign]] keeps in values
    * nothing erases; nor any copy the JVM makes on its own (a moving collector leaves the space it
    * evacuates as it was).
    */
  final class Jvm private (random: SecureRandom) extends FnDsaLeafSigner:
    def publicKey(seed: Array[Byte]): Either[PqKesKey.Failure, Bytes] =
      pair(seed).map { made =>
        made.erase()
        made.verifyingKey
      }

    def expand(seed: Array[Byte]): Either[PqKesKey.Failure, Expanded] =
      pair(seed).map(made => new Expanded(made.signing, made.verifyingKey))

    def sign(key: Expanded, message: Bytes): Either[PqKesKey.Failure, Bytes] =
      FnDsaSign.Entropy
        .drawn(random)
        .leftMap(Refusal.Entropy(_))
        .flatMap(entropy =>
          // the wrapper is read by the signer and not kept, so the key is erased after it
          FnDsaSign
            .sign(Bytes.wrap(key.signing), Bytes.empty, message, entropy)
            .leftMap(Refusal.Sign(_))
        )
        .leftMap(PqKesKey.Failure.Jvm(_))

    private def pair(seed: Array[Byte]): Either[PqKesKey.Failure, FnDsaKeygen.KeyPair] =
      // the wrapper is read by key generation and not kept: the seed is its caller's to erase
      FnDsaKeygen
        .fromSeed(Bytes.wrap(seed))
        .leftMap(refusal => PqKesKey.Failure.Jvm(Refusal.Keygen(refusal)))

  object Jvm:
    /** A leaf with a `SecureRandom` of its own. */
    def make[F[_]: Sync]: F[Jvm] = Sync[F].delay(new Jvm(new SecureRandom))

    /** A leaf that draws its signatures' entropy from `random`, for the suites. */
    private[jvm] def drawingFrom(random: SecureRandom): Jvm = new Jvm(random)

  /** The library's leaf, through the functions of `native/pqshim` that the cold key's scheme has
    * (`pqcrypto.PublicKeyObject` and `pqcrypto.SignObject`, gouroboros 21e6ecb575
    * `pqcrypto/sign.go:64-88`), which are the KES leaf's (`fndsaScheme`, `:199-219`). Those take
    * the seed, not the expanded key, so the key this leaf holds is the seed itself and the library
    * derives the key again for every signature, as `fndsaLeaf.Sign` does (`kes/leaf.go:97-104`).
    */
  final case class Library(shim: PqShim) extends FnDsaLeafSigner:
    def publicKey(seed: Array[Byte]): Either[PqKesKey.Failure, Bytes] =
      body(shim.publicKeyObject(PqAlgorithm.FnDsa512, Bytes.fromArray(seed)), PqKind.PublicKey)

    def expand(seed: Array[Byte]): Either[PqKesKey.Failure, Expanded] =
      publicKey(seed).map(new Expanded(seed.clone(), _))

    def sign(key: Expanded, message: Bytes): Either[PqKesKey.Failure, Bytes] =
      body(
        shim.signObject(PqAlgorithm.FnDsa512, Bytes.fromArray(key.signing), message),
        PqKind.Signature
      )

    /** The body of the FN-DSA-512 object of `kind` the library returned; an object of another
      * scheme, kind or size is outside the function's contract.
      */
    private def body(
        made: Either[PqShim.Failure, Bytes],
        kind: PqKind
    ): Either[PqKesKey.Failure, Bytes] =
      made
        .flatMap(bytes =>
          PqObject
            .parseAs(bytes, kind)
            .toOption
            .filter(_.algorithm == PqAlgorithm.FnDsa512)
            .map(_.body)
            .toRight(PqShim.Failure.UnexpectedResult(bytes.size.toLong))
        )
        .leftMap(PqKesKey.Failure.Library(_))
