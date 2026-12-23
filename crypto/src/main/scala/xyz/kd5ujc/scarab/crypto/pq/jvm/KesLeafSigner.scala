// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.crypto.pq.jvm

import cats.syntax.either.*
import java.util.Arrays
import org.bouncycastle.crypto.params.{MLDSAParameters, MLDSAPrivateKeyParameters}
import org.bouncycastle.crypto.signers.MLDSASigner
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.pq.PqKesKey

/** The signing side of the leaf of a KES scheme ([[KesLeaf]]), gouroboros's `LeafScheme`
  * (21e6ecb575 `kes/sum_leaf.go:27-59`): the leaf key of a 32-byte seed, the key the active leaf
  * holds and a signature with it. [[SumKesSigning]] builds the tree on it; [[KesLeafSigner.of]]
  * gives the signer of a scheme's leaf.
  */
trait KesLeafSigner:
  /** The verifying key of the leaf of `seed`; `seed` is the caller's, which it erases. */
  def publicKey(seed: Array[Byte]): Either[PqKesKey.Failure, Bytes]

  /** The key of the leaf of `seed`, for the period it is active in; `seed` is the caller's. */
  def expand(seed: Array[Byte]): Either[PqKesKey.Failure, KesLeafSigner.Expanded]

  /** `message` signed with the leaf key `key`. */
  def sign(key: KesLeafSigner.Expanded, message: Bytes): Either[PqKesKey.Failure, Bytes]

object KesLeafSigner:
  /** A leaf's key, made by [[KesLeafSigner.expand]]: what its signer signs with, a copy this value
    * owns and [[erase]] zeroes, and the leaf's verifying key.
    */
  final class Expanded private[jvm] (private[jvm] val signing: Array[Byte], val verifying: Bytes):
    private[jvm] def copied: Expanded = new Expanded(signing.clone(), verifying)
    private[jvm] def erase(): Unit = Arrays.fill(signing, 0.toByte)

  /** The signer of `leaf`: `fnDsa` for FN-DSA-512, whichever implementation it is, and the JVM's
    * [[MlDsa44]] for ML-DSA-44.
    */
  def of(leaf: KesLeaf, fnDsa: FnDsaLeafSigner): KesLeafSigner = leaf match
    case KesLeaf.FnDsa512 => fnDsa
    case KesLeaf.MlDsa44  => MlDsa44

  /** The ML-DSA-44 leaf of gouroboros 30d54e0c51e9 (`mldsa44Leaf`, `kes/leaf.go:146-192`): the
    * 32-byte seed is the seed ξ of FIPS 204's `ML-DSA.KeyGen_internal` (Go's
    * `crypto/mldsa.NewPrivateKey`), the verifying key is 1312 bytes, and a signature is FIPS 204's
    * deterministic variant in pure mode with the empty context (`SignDeterministic(msg, nil)`),
    * 2420 bytes, a function of the seed and the message. Bouncy Castle's ML-DSA computes both. The
    * leaf expands no key (it is no `keyExpander`, `sum_leaf.go:49-59`), so the key it holds is the
    * seed and each signature derives the key again, as `SumScheme.signLeaf` does for it
    * (`sum_leaf.go:410-428`). Bouncy Castle's key objects are not erased. Variable time.
    */
  object MlDsa44 extends KesLeafSigner:
    private def privateKey(seed: Array[Byte]): Either[PqKesKey.Failure, MLDSAPrivateKeyParameters] =
      Either
        .catchNonFatal(new MLDSAPrivateKeyParameters(MLDSAParameters.ml_dsa_44, seed.clone()))
        .leftMap(PqKesKey.Failure.MlDsaLeaf(_))

    def publicKey(seed: Array[Byte]): Either[PqKesKey.Failure, Bytes] =
      privateKey(seed).map(key => Bytes.wrap(key.getPublicKeyParameters.getEncoded))

    def expand(seed: Array[Byte]): Either[PqKesKey.Failure, Expanded] =
      publicKey(seed).map(new Expanded(seed.clone(), _))

    def sign(key: Expanded, message: Bytes): Either[PqKesKey.Failure, Bytes] =
      privateKey(key.signing).flatMap { leaf =>
        Either
          .catchNonFatal {
            val signer = new MLDSASigner()
            signer.init(true, leaf)
            message.withRange((array, offset, size) => signer.update(array, offset, size))
            Bytes.wrap(signer.generateSignature())
          }
          .leftMap(PqKesKey.Failure.MlDsaLeaf(_))
      }
