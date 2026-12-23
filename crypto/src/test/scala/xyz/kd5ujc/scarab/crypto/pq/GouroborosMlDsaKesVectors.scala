// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.crypto.pq

import io.circe.{Decoder, Json, parser}
import java.nio.file.{Files, Path}
import xyz.kd5ujc.scarab.codec.Bytes

/** The vectors of `fixtures/pq/gouroboros-mldsa-kes`, written by gouroboros v0.227.4's own KES
  * schemes over an ML-DSA-44 leaf (`fixtures/pq/README.md` has their provenance): for each scheme
  * two keys from public seeds, each one's root and, at all 64 periods, the SHA-256 of its data, of
  * its signature object over [[message]] and of its key file's CBOR; key 0's signature objects at a
  * few periods in full; and gouroboros's verdicts on edits of them.
  */
object GouroborosMlDsaKesVectors:
  /** What a case did to a signature object before verifying it. */
  enum Edit:
    case Unchanged
    case Flipped(offset: Int, mask: Int)
    case Replaced(offset: Int, value: Int)
    case Truncated(bytes: Int)
    case Extended(bytes: Int)
    case Renamed(algorithm: Int)

    def of(signature: Bytes): Bytes =
      val in = signature.toArray
      this match
        case Unchanged               => signature
        case Flipped(offset, mask)   => Bytes.wrap(in.updated(offset, (in(offset) ^ mask).toByte))
        case Replaced(offset, value) => Bytes.wrap(in.updated(offset, value.toByte))
        case Truncated(bytes)        => Bytes.wrap(in.take(in.length - bytes))
        case Extended(bytes)         => Bytes.wrap(in ++ new Array[Byte](bytes))
        case Renamed(algorithm) =>
          Bytes.wrap(in.updated(1, (algorithm >>> 8).toByte).updated(2, algorithm.toByte))

  /** `KESVerifyObject` 's answer: true, false, or an error. */
  enum Verdict:
    case Valid, Invalid, Malformed

  final case class Period(period: Int, data: Bytes, signature: Bytes, keyFile: Bytes)

  final case class Key(
      seed: Bytes,
      root: Bytes,
      periods: Vector[Period],
      signatures: Map[Int, Bytes]
  )

  final case class Tampered(
      description: String,
      signaturePeriod: Int,
      verifyPeriod: Long,
      rootOfKey: Int,
      otherMessage: Boolean,
      edit: Edit,
      verdict: Verdict
  )

  final case class Scheme(
      scheme: PqKesScheme,
      algorithm: Int,
      verificationKeySize: Int,
      signatureSize: Int,
      secretKeySize: Int,
      keys: Vector[Key],
      tampered: Vector[Tampered]
  )

  private def orThrow[E, A](e: Either[E, A]): A =
    e.fold(error => throw new IllegalStateException(error.toString), identity)

  private val document: Json =
    orThrow(
      parser.parse(Files.readString(Path.of("fixtures/pq/gouroboros-mldsa-kes/vectors.json")))
    )

  private def get[A: Decoder](j: Json, name: String): A = orThrow(j.hcursor.get[A](name))
  private def hex(j: Json, name: String): Bytes = orThrow(Bytes.fromHex(get[String](j, name)))

  private def scheme(name: String): PqKesScheme = name match
    case "sum6-ml-dsa-44"                => PqKesScheme.Sum6MlDsa44
    case "hashed-compact-sum6-ml-dsa-44" => PqKesScheme.HashedCompactSum6MlDsa44
    case other => throw new IllegalStateException(s"a scheme the suite does not know: $other")

  private def edit(j: Json): Edit =
    val offset = get[Int](j, "offset")
    val value = get[Int](j, "value")
    get[String](j, "kind") match
      case "none"      => Edit.Unchanged
      case "xor"       => Edit.Flipped(offset, value)
      case "set"       => Edit.Replaced(offset, value)
      case "truncate"  => Edit.Truncated(value)
      case "append"    => Edit.Extended(value)
      case "algorithm" => Edit.Renamed(value)
      case other => throw new IllegalStateException(s"an edit the suite does not know: $other")

  private def verdict(name: String): Verdict = name match
    case "valid"     => Verdict.Valid
    case "invalid"   => Verdict.Invalid
    case "malformed" => Verdict.Malformed
    case other => throw new IllegalStateException(s"a verdict the suite does not know: $other")

  private def key(j: Json): Key =
    Key(
      hex(j, "seed"),
      hex(j, "root"),
      get[Vector[Json]](j, "periods").map(p =>
        Period(
          get[Int](p, "period"),
          hex(p, "data_sha256"),
          hex(p, "signature_sha256"),
          hex(p, "key_file_cbor_sha256")
        )
      ),
      // a key without full signatures has `null` here, Go's encoding of an empty slice
      get[Option[Vector[Json]]](j, "signatures").toVector.flatten
        .map(s => get[Int](s, "period") -> hex(s, "object"))
        .toMap
    )

  /** Whether a case's `message` names [[otherMessage]]. */
  private def other(name: String): Boolean = name match
    case "message" => false
    case "other"   => true
    case unknown => throw new IllegalStateException(s"a message the suite does not know: $unknown")

  private def tampered(j: Json): Tampered =
    Tampered(
      get[String](j, "description"),
      get[Int](j, "signature_period"),
      get[Long](j, "verify_period"),
      get[Int](j, "root_of_key"),
      other(get[String](j, "message")),
      edit(get[Json](j, "edit")),
      verdict(get[String](j, "verdict"))
    )

  val gouroboros: String = get[String](document, "gouroboros")
  val bursa: String = get[String](document, "bursa")
  val message: Bytes = hex(document, "message")
  val otherMessage: Bytes = hex(document, "other_message")
  val keyFileType: String = get[String](document, "key_file_type")
  val keyFileDescription: String = get[String](document, "key_file_description")

  val schemes: Vector[Scheme] = get[Vector[Json]](document, "schemes").map(j =>
    Scheme(
      scheme(get[String](j, "genesis")),
      get[Int](j, "algorithm"),
      get[Int](j, "verification_key_size"),
      get[Int](j, "signature_size"),
      get[Int](j, "secret_key_size"),
      get[Vector[Json]](j, "keys").map(key),
      get[Vector[Json]](j, "tampered").map(tampered)
    )
  )
