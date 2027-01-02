// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.crypto.pq.jvm

import cats.syntax.either.*
import org.bouncycastle.crypto.params.{
  MLDSAParameters,
  MLDSAPublicKeyParameters,
  SLHDSAParameters,
  SLHDSAPublicKeyParameters
}
import org.bouncycastle.crypto.signers.{MLDSASigner, SLHDSASigner}
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.pq.{PqAlgorithm, PqKesScheme, PqKind, PqObject, PqShim}

/** The signature and KES verifications of [[xyz.kd5ujc.scarab.crypto.pq.PqVerifier]] on the JVM,
  * with the answers gouroboros 21e6ecb575 gives: `Right(false)` for well-formed objects that do not
  * verify, `Left(Failure.Malformed)` where it returns an error, and a library that threw as
  * `Failure.Defect`. ML-DSA and SLH-DSA are Bouncy Castle's (pure, empty context, as Go's
  * `crypto/mldsa` and circl's `slhdsa` verify them there); FN-DSA-512 and the KES schemes are
  * [[FnDsa512]] and [[SumKes]]. A prototype, not for production use.
  */
object Signatures:
  import PqShim.Failure

  /** `VerifyObject` (`pqcrypto/sign.go:88-109`): a key object and a signature object of one
    * signature scheme, then that scheme's verdict.
    */
  def verifyObject(key: Bytes, message: Bytes, signature: Bytes): Either[Failure, Boolean] =
    (for
      k <- PqObject.parseAs(key, PqKind.PublicKey).toOption
      s <- PqObject.parseAs(signature, PqKind.Signature).toOption
      if k.algorithm == s.algorithm
      verify <- scheme(k.algorithm)
    yield verify(k.body, message, s.body)).getOrElse(Left(Failure.Malformed))

  /** `KESVerifyObject` (`pqcrypto/kes.go:77-92`): a signature object of a KES scheme, verified
    * under the raw root key `root`.
    */
  def kesVerifyObject(
      root: Bytes,
      period: Long,
      message: Bytes,
      signature: Bytes
  ): Either[Failure, Boolean] =
    (for
      s <- PqObject.parseAs(signature, PqKind.Signature).toOption
      scheme <- kesScheme(s.algorithm)
    yield (s, scheme)).toRight(Failure.Malformed).flatMap { (s, scheme) =>
      SumKes.verify(scheme, root, period, message, s.body)
    }

  /** The signature schemes (`signatureSchemes`, `sign.go:44-50`); `Scheme` refuses the rest. */
  private def scheme(
      algorithm: PqAlgorithm
  ): Option[(Bytes, Bytes, Bytes) => Either[Failure, Boolean]] =
    algorithm match
      case PqAlgorithm.MlDsa44        => Some(mlDsa(MLDSAParameters.ml_dsa_44))
      case PqAlgorithm.MlDsa65        => Some(mlDsa(MLDSAParameters.ml_dsa_65))
      case PqAlgorithm.MlDsa87        => Some(mlDsa(MLDSAParameters.ml_dsa_87))
      case PqAlgorithm.SlhDsaSha2128s => Some(slhDsaSha2128s)
      case PqAlgorithm.FnDsa512       => Some((k, m, s) => Right(FnDsa512.verify(k, m, s)))
      case PqAlgorithm.Sum6KesFnDsa512 | PqAlgorithm.HashedCompactSum6KesFnDsa512 |
          PqAlgorithm.Sum6KesMlDsa44 | PqAlgorithm.HashedCompactSum6KesMlDsa44 |
          PqAlgorithm.LaV128Fs | PqAlgorithm.FnDsa512VoteList =>
        None

  /** `KESSchemeOf` (`kes.go:24-35`; gouroboros 30d54e0c51e9 `pqcrypto/kes.go:26-39`). */
  private def kesScheme(algorithm: PqAlgorithm): Option[PqKesScheme] = algorithm match
    case PqAlgorithm.Sum6KesFnDsa512              => Some(PqKesScheme.Sum6FnDsa512)
    case PqAlgorithm.HashedCompactSum6KesFnDsa512 => Some(PqKesScheme.HashedCompactSum6FnDsa512)
    case PqAlgorithm.Sum6KesMlDsa44               => Some(PqKesScheme.Sum6MlDsa44)
    case PqAlgorithm.HashedCompactSum6KesMlDsa44  => Some(PqKesScheme.HashedCompactSum6MlDsa44)
    case PqAlgorithm.MlDsa44 | PqAlgorithm.MlDsa65 | PqAlgorithm.MlDsa87 |
        PqAlgorithm.SlhDsaSha2128s | PqAlgorithm.FnDsa512 | PqAlgorithm.LaV128Fs |
        PqAlgorithm.FnDsa512VoteList =>
      None

  /** `mldsaScheme.Verify` (`sign.go:149-155`): the key decodes at its size (checked by the object),
    * and the signature verifies with no context.
    */
  private[jvm] def mlDsa(parameters: MLDSAParameters)(
      key: Bytes,
      message: Bytes,
      signature: Bytes
  ): Either[Failure, Boolean] =
    provider(mlDsaVerdict(parameters, key, message, signature))

  /** `slhdsaScheme.Verify` (`sign.go:191-197`), with no context. */
  private def slhDsaSha2128s(
      key: Bytes,
      message: Bytes,
      signature: Bytes
  ): Either[Failure, Boolean] =
    provider(verifySlhDsaSha2128s(key, message, signature))

  /** Pure ML-DSA-44 with an empty context on a key and a signature of the parameter set's sizes, as
    * the CIP-0206 builtins verify them (plutigo 5a9a468 `cek/pq_signature.go:64-77`, Go's
    * `crypto/mldsa` with nil options); an exception Bouncy Castle throws is kept, not a "no".
    */
  def verifyMlDsa44(key: Bytes, message: Bytes, signature: Bytes): Either[Throwable, Boolean] =
    mlDsaVerdict(MLDSAParameters.ml_dsa_44, key, message, signature)

  /** [[verifyMlDsa44]] for ML-DSA-65. */
  def verifyMlDsa65(key: Bytes, message: Bytes, signature: Bytes): Either[Throwable, Boolean] =
    mlDsaVerdict(MLDSAParameters.ml_dsa_65, key, message, signature)

  /** [[verifyMlDsa44]] for ML-DSA-87. */
  def verifyMlDsa87(key: Bytes, message: Bytes, signature: Bytes): Either[Throwable, Boolean] =
    mlDsaVerdict(MLDSAParameters.ml_dsa_87, key, message, signature)

  /** Pure SLH-DSA-SHA2-128s with an empty context on a key of 32 bytes and a signature of 7,856, as
    * the CIP-0206 builtins verify them (plutigo 5a9a468 `cek/pq_signature.go:79-85`, circl's
    * `slhdsa.Verify` with a nil context); an exception Bouncy Castle throws is kept.
    */
  def verifySlhDsaSha2128s(
      key: Bytes,
      message: Bytes,
      signature: Bytes
  ): Either[Throwable, Boolean] =
    Either.catchNonFatal {
      val signer = new SLHDSASigner()
      signer.init(false, new SLHDSAPublicKeyParameters(SLHDSAParameters.sha2_128s, key.toArray))
      signer.verifySignature(message.toArray, signature.toArray)
    }

  private def mlDsaVerdict(
      parameters: MLDSAParameters,
      key: Bytes,
      message: Bytes,
      signature: Bytes
  ): Either[Throwable, Boolean] =
    Either.catchNonFatal {
      val signer = new MLDSASigner()
      signer.init(false, new MLDSAPublicKeyParameters(parameters, key.toArray))
      message.withRange((array, offset, size) => signer.update(array, offset, size))
      signer.verifySignature(signature.toArray)
    }

  /** A verdict of Bouncy Castle; an exception it throws is the library's failure, not a "no". */
  private def provider(verdict: Either[Throwable, Boolean]): Either[Failure, Boolean] =
    verdict.leftMap(Failure.Defect(_))
