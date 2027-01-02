// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.uplc.builtin.extended

import cats.syntax.either.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.pq.jvm.Signatures as PqSignatures

/** Which argument of a CIP-0206 builtin an object is, and the kind byte its header must hold
  * (`pqKindPublicKey`, `pqKindSignature`, plutigo 5a9a468 `cek/pq_signature.go:33-34`).
  */
enum Cip0206Part(val kind: Int, val label: String):
  case PublicKey extends Cip0206Part(0x01, "public key")
  case Signature extends Cip0206Part(0x02, "signature")

/** One parameter set a CIP-0206 builtin verifies: its identifier, the sizes of its bodies and its
  * verdict (`pqScheme`, plutigo 5a9a468 `cek/pq_signature.go:43-48`).
  */
final case class Cip0206Scheme(
    id: Int,
    publicKeySize: Int,
    signatureSize: Int,
    verify: (Bytes, Bytes, Bytes) => Either[Throwable, Boolean]
)

/** The parameter sets of each CIP-0206 builtin (`mlDsaSchemes`, `slhDsaSchemes`, plutigo 5a9a468
  * `cek/pq_signature.go:37-62`): ML-DSA-44, -65 and -87 for `verifyMlDsaSignature`,
  * SLH-DSA-SHA2-128s for `verifySlhDsaSignature`. The sizes are FIPS 204's and FIPS 205's, the ones
  * `PqAlgorithm` gives the same identifiers.
  */
enum Cip0206Family(val schemes: Vector[Cip0206Scheme]):
  case MlDsa
      extends Cip0206Family(
        Vector(
          Cip0206Scheme(0x0001, 1312, 2420, PqSignatures.verifyMlDsa44),
          Cip0206Scheme(0x0002, 1952, 3309, PqSignatures.verifyMlDsa65),
          Cip0206Scheme(0x0003, 2592, 4627, PqSignatures.verifyMlDsa87)
        )
      )
  case SlhDsa
      extends Cip0206Family(
        Vector(Cip0206Scheme(0x0004, 32, 7856, PqSignatures.verifySlhDsaSha2128s))
      )

  def scheme(id: Int): Option[Cip0206Scheme] = schemes.find(_.id == id)

/** Why a CIP-0206 builtin fails on its objects, in the order plutigo 5a9a468 checks them
  * (`decodePQObject` and `verifyPQObjects`, `cek/pq_signature.go:87-141`): each fails the builtin
  * (`ErrCodeInvalidArgument`, lines 186-193), where a well-formed pair that does not verify is
  * `False`. The line is plutigo's message.
  */
enum Cip0206Failure extends LogLines:
  case ShorterThanHeader(part: Cip0206Part, size: Int)
  case UnsupportedVersion(part: Cip0206Part, version: Int)
  case OtherKind(part: Cip0206Part, kind: Int)
  case AlgorithmMismatch(key: Int, signature: Int)
  case UnsupportedAlgorithm(id: Int)
  case BodySize(part: Cip0206Part, actual: Int, expected: Int)

  def lines: Vector[String] = Vector(this match
    case ShorterThanHeader(p, n)  => s"${p.label}: object of $n bytes is shorter than its header"
    case UnsupportedVersion(p, v) => f"${p.label}: unsupported encoding version 0x$v%02x"
    case OtherKind(p, k)          => f"${p.label}: object kind 0x$k%02x, expected 0x${p.kind}%02x"
    case AlgorithmMismatch(k, s) =>
      f"public key algorithm 0x$k%04x does not match signature algorithm 0x$s%04x"
    case UnsupportedAlgorithm(id) => f"unsupported algorithm 0x$id%04x"
    case BodySize(p, actual, expected) =>
      s"${p.label} body of $actual bytes, expected $expected")

/** The two CIP-0206 prototype builtins of Dingo's post-quantum prototype, which no plutus release
  * has (plutigo 5a9a468 `cek/pq_signature.go`). Keys and signatures are versioned objects:
  * `0x01 || algorithm (u16, big-endian) || kind || body`. A malformed object fails the builtin; a
  * well-formed pair that does not verify is `False`. The costing runs before any check, as the
  * machine costs every builtin once it is saturated (`CostThreeExMem` before `verifyPQObjects`,
  * lines 176-186).
  */
object Cip0206:
  type Verdict = Either[Cip0206Failure | LibraryDefect, Boolean]

  private val Version = 0x01
  private val HeaderSize = 4

  /** `decodePQObject` (`cek/pq_signature.go:87-100`): the identifier and the body of an object of
    * `part`, whose version and kind byte are checked first.
    */
  private def decoded(part: Cip0206Part, bytes: Bytes): Either[Cip0206Failure, (Int, Bytes)] =
    bytes.bigEndian(0, HeaderSize) match
      case None => Left(Cip0206Failure.ShorterThanHeader(part, bytes.size))
      case Some(header) =>
        val version = (header >>> 24).toInt & 0xff
        val id = (header >>> 8).toInt & 0xffff
        val kind = header.toInt & 0xff
        if version != Version then Left(Cip0206Failure.UnsupportedVersion(part, version))
        else if kind != part.kind then Left(Cip0206Failure.OtherKind(part, kind))
        else Right((id, bytes.drop(HeaderSize)))

  private def sized(part: Cip0206Part, body: Bytes, expected: Int): Either[Cip0206Failure, Unit] =
    Either.cond(body.size == expected, (), Cip0206Failure.BodySize(part, body.size, expected))

  /** `verifyPQObjects` (`cek/pq_signature.go:102-141`) for `family`: both objects, their algorithms
    * equal and of the family, the bodies of the scheme's sizes, then its verdict; an exception the
    * library throws is a defect, not a verdict (plutigo recovers a panic as a failure of the
    * builtin, lines 143-152, which Bouncy Castle is not expected to need on bodies of these sizes).
    */
  def verify(family: Cip0206Family, key: Bytes, message: Bytes, signature: Bytes): Verdict =
    val checked =
      for
        (keyId, keyBody) <- decoded(Cip0206Part.PublicKey, key)
        (signatureId, signatureBody) <- decoded(Cip0206Part.Signature, signature)
        _ <- Either.cond(
          keyId == signatureId,
          (),
          Cip0206Failure.AlgorithmMismatch(keyId, signatureId)
        )
        scheme <- family.scheme(keyId).toRight(Cip0206Failure.UnsupportedAlgorithm(keyId))
        _ <- sized(Cip0206Part.PublicKey, keyBody, scheme.publicKeySize)
        _ <- sized(Cip0206Part.Signature, signatureBody, scheme.signatureSize)
      yield (scheme, keyBody, signatureBody)
    checked.flatMap[Cip0206Failure | LibraryDefect, Boolean]((scheme, keyBody, signatureBody) =>
      scheme.verify(keyBody, message, signatureBody).leftMap(LibraryDefect.Thrown(_))
    )
