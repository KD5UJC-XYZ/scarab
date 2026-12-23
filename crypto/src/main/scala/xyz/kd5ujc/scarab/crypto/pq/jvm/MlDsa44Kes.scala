// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.crypto.pq.jvm

import cats.syntax.either.*
import java.security.SecureRandom
import org.bouncycastle.crypto.engines.ChaChaEngine
import org.bouncycastle.crypto.params.{
  KeyParameter,
  MLDSAParameters,
  MLDSAPrivateKeyParameters,
  ParametersWithIV,
  ParametersWithRandom
}
import org.bouncycastle.crypto.signers.MLDSASigner
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.crypto.pq.PqShim.Failure
import xyz.kd5ujc.scarab.crypto.pq.jvm.SumKes.{Construction, Form}

/** Sum6KES signing keys over an ML-DSA-44 leaf (CIP-0213), in either of [[SumKes.Form]]: key
  * generation from a 32-byte seed, signing and evolving, with the seed expansion, tree and
  * signature layout of cardano-base's `SumKES` and gouroboros 21e6ecb575's `SumScheme`
  * (`kes/sum_leaf.go`: `keyGen` `:254-296`, `sign` `:370-397`, `update` `:479-503`; `expandSeed`,
  * `kes/sign.go:209-219`). Its signatures verify with [[SumKes.verify]]. ML-DSA-44 is Bouncy
  * Castle's, pure, with the empty context.
  *
  * For vectors, timings and comparisons only: no network signs with this leaf, a key is an
  * immutable value that keeps every seed it was made with (evolving returns a new key and erases
  * nothing), and nothing reads or writes a key file. A prototype, variable time, not for production
  * use.
  */
object MlDsa44Kes:
  val KeySize = 1312
  val SignatureSize = 2420
  val SeedSize = 32

  /** How a leaf's 32-byte seed becomes the seed ξ of FIPS 204's `ML-DSA.KeyGen_internal`. */
  enum Derivation:
    /** ξ is the leaf seed itself, as CIP-0213's "Leaf and key generation" reads ("Key generation
      * uses the existing 32 byte KES seed path as the ML-DSA seed"), and as Go's
      * `crypto/mldsa.NewPrivateKey` makes a key from a seed.
      */
    case Direct

    /** ξ is the first 32 bytes of the ChaCha20 stream (the original 64-bit nonce form, nonce and
      * counter zero) keyed by the leaf seed: what the proposal's reference instantiation does
      * (`kes-mldsa/src/main.rs:146-152` at quantova-inc/cardano-pq-tooling `eec3418297`, a
      * `ChaCha20Rng` from the seed given to `fips204` 's `try_keygen_with_rng`), and the keys of
      * its vectors.
      */
    case ChaCha20

  /** The 32 bytes `rnd` of FIPS 204's signing. */
  enum Randomness:
    /** `rnd` all zero: FIPS 204's deterministic variant, Go's `SignDeterministic`. */
    case Deterministic

    /** `rnd` drawn from `random` for every signature: FIPS 204's hedged variant. */
    case Hedged(random: SecureRandom)

  /** A leaf scheme: how its keys come from seeds and how it signs. A seed of another size than 32
    * bytes is `Malformed`, as gouroboros's `checkSeed` refuses one for ML-DSA
    * (`pqcrypto/sign.go:111-130`): Bouncy Castle would read 2,560 bytes as an encoded private key,
    * and ChaCha20 would take 16 bytes as its key.
    */
  final case class Leaf(derivation: Derivation, randomness: Randomness):
    private def privateKey(seed: Bytes): Either[Failure, MLDSAPrivateKeyParameters] =
      Either.cond(seed.size == SeedSize, seed, Failure.Malformed).flatMap { checked =>
        Either
          .catchNonFatal(
            new MLDSAPrivateKeyParameters(MLDSAParameters.ml_dsa_44, xi(checked).toArray)
          )
          .leftMap(Failure.Defect(_))
      }

    private def xi(seed: Bytes): Bytes = derivation match
      case Derivation.Direct   => seed
      case Derivation.ChaCha20 => chaCha20(seed, SeedSize)

    /** The leaf key of `seed`: 1312 bytes. */
    def publicKey(seed: Bytes): Either[Failure, Bytes] =
      privateKey(seed).map(key => Bytes.wrap(key.getPublicKeyParameters.getEncoded))

    /** `message` signed with the leaf key of `seed`: 2420 bytes. */
    def sign(seed: Bytes, message: Bytes): Either[Failure, Bytes] =
      privateKey(seed).flatMap { key =>
        Either
          .catchNonFatal {
            val signer = new MLDSASigner()
            randomness match
              case Randomness.Deterministic => signer.init(true, key)
              case Randomness.Hedged(random) =>
                signer.init(true, new ParametersWithRandom(key, random))
            message.withRange((array, offset, size) => signer.update(array, offset, size))
            Bytes.wrap(signer.generateSignature())
          }
          .leftMap(Failure.Defect(_))
      }

  /** The first `size` bytes of the ChaCha20 stream keyed by the 32 bytes `key`, with nonce and
    * counter zero (Bouncy Castle's `ChaChaEngine`, 20 rounds, the 64-bit nonce form of
    * `rand_chacha` 0.3's `ChaCha20Rng`).
    */
  private[jvm] def chaCha20(key: Bytes, size: Int): Bytes =
    val engine = new ChaChaEngine(20)
    engine.init(true, new ParametersWithIV(new KeyParameter(key.toArray), new Array[Byte](8)))
    val stream = new Array[Byte](size)
    engine.processBytes(new Array[Byte](size), 0, size, stream, 0)
    Bytes.wrap(stream)

  /** A subtree of the key: the leaf's seed, or a level with its two children's node keys and the
    * child the current period is in. While the period is in the left half the right half's seed is
    * kept; it makes the right subtree when the left one is spent.
    */
  private enum Node:
    case Leaf(seed: Bytes)
    case InLeft(child: Node, rightSeed: Bytes, leftKey: Bytes, rightKey: Bytes)
    case InRight(child: Node, leftKey: Bytes, rightKey: Bytes)

    /** Nothing of the seeds a subtree holds. */
    override def toString: String = "MlDsa44Kes.Node(<secret>)"

  /** A Sum6KES signing key at `period`, under the root key `root`. */
  final class SigningKey private[MlDsa44Kes] (
      val construction: Construction,
      val leaf: Leaf,
      val period: Int,
      val root: Bytes,
      node: Node
  ):
    /** `message` signed at this key's period: [[Construction.signatureSize]] bytes. */
    def sign(message: Bytes): Either[Failure, Bytes] = signed(construction, leaf, node, message)

    /** The key of the next period, `None` after the last (`Update`, `sum_leaf.go:448-477`). */
    def evolve: Either[Failure, Option[SigningKey]] =
      evolved(construction, leaf, node, SumKes.Depth).map(
        _.map(next => new SigningKey(construction, leaf, period + 1, root, next))
      )

  /** The key of `seed` at period 0 (`KeyGen`, `sum_leaf.go:222-248`); a seed of another size than
    * 32 bytes is malformed.
    */
  def generate(form: Form, leaf: Leaf, seed: Bytes): Either[Failure, SigningKey] =
    val construction = Construction(KesLeaf.MlDsa44, form)
    for
      _ <- Either.cond(seed.size == SeedSize, (), Failure.Malformed)
      made <- made(construction, leaf, seed, SumKes.Depth)
    yield new SigningKey(construction, leaf, 0, made._2, made._1)

  /** The root key of `seed` alone, every leaf key made once (`publicKeyFromSeed`,
    * `sum_leaf.go:298-315`).
    */
  def rootOf(form: Form, leaf: Leaf, seed: Bytes): Either[Failure, Bytes] =
    Either
      .cond(seed.size == SeedSize, (), Failure.Malformed)
      .flatMap(_ => nodeKey(Construction(KesLeaf.MlDsa44, form), leaf, seed, SumKes.Depth))

  /** `expandSeed` (`kes/sign.go:209-219`): Blake2b-256 of the separator and the seed. */
  private def expand(seed: Bytes, separator: Byte): Bytes =
    Blake2b.hash256.hash(Bytes.wrap(Array(separator)) ++ seed)

  /** A subtree of `depth` at its first period, and its node key (`keyGen`). */
  private def made(
      construction: Construction,
      leaf: Leaf,
      seed: Bytes,
      depth: Int
  ): Either[Failure, (Node, Bytes)] =
    if depth == 0 then
      leaf.publicKey(seed).map(key => (Node.Leaf(seed), construction.leafNode(key)))
    else
      val right = expand(seed, 0x02)
      for
        left <- made(construction, leaf, expand(seed, 0x01), depth - 1)
        rightKey <- nodeKey(construction, leaf, right, depth - 1)
      yield (
        Node.InLeft(left._1, right, left._2, rightKey),
        construction.innerNode(left._2, rightKey)
      )

  /** The node key of the subtree of `seed` at `depth`. */
  private def nodeKey(
      construction: Construction,
      leaf: Leaf,
      seed: Bytes,
      depth: Int
  ): Either[Failure, Bytes] =
    if depth == 0 then leaf.publicKey(seed).map(construction.leafNode)
    else
      for
        left <- nodeKey(construction, leaf, expand(seed, 0x01), depth - 1)
        right <- nodeKey(construction, leaf, expand(seed, 0x02), depth - 1)
      yield construction.innerNode(left, right)

  /** `sign` (`sum_leaf.go:370-397`, `signLeaf` `:410-444`): the leaf's signature (and its key, in
    * the hashed form), then from the bottom level up both children's keys, or in the hashed form
    * the sibling of the child the period is in.
    */
  private def signed(
      construction: Construction,
      leaf: Leaf,
      node: Node,
      message: Bytes
  ): Either[Failure, Bytes] = node match
    case Node.Leaf(seed) =>
      construction.form match
        case Form.Plain => leaf.sign(seed, message)
        case Form.HashedCompact =>
          for
            signature <- leaf.sign(seed, message)
            key <- leaf.publicKey(seed)
          yield signature ++ key
    case Node.InLeft(child, _, left, right) =>
      signed(construction, leaf, child, message).map(below =>
        construction.form match
          case Form.Plain         => below ++ left ++ right
          case Form.HashedCompact => below ++ right
      )
    case Node.InRight(child, left, right) =>
      signed(construction, leaf, child, message).map(below =>
        construction.form match
          case Form.Plain         => below ++ left ++ right
          case Form.HashedCompact => below ++ left
      )

  /** `update` (`sum_leaf.go:479-503`): the subtree's next period, `None` once it is spent. A spent
    * left half gives way to the right one, made from the seed kept for it, whose seed is then
    * dropped.
    */
  private def evolved(
      construction: Construction,
      leaf: Leaf,
      node: Node,
      depth: Int
  ): Either[Failure, Option[Node]] = node match
    case Node.Leaf(_) => Right(None)
    case Node.InLeft(child, rightSeed, left, right) =>
      evolved(construction, leaf, child, depth - 1).flatMap {
        case Some(next) => Right(Some(Node.InLeft(next, rightSeed, left, right)))
        case None =>
          made(construction, leaf, rightSeed, depth - 1).map(fresh =>
            Some(Node.InRight(fresh._1, left, right))
          )
      }
    case Node.InRight(child, left, right) =>
      evolved(construction, leaf, child, depth - 1).map(_.map(Node.InRight(_, left, right)))
