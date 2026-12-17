// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.crypto.pq

import io.circe.{Decoder, Json, parser}
import java.nio.file.{Files, Path}
import xyz.kd5ujc.scarab.codec.Bytes

/** The CIP-0206 test vectors of `fixtures/pq/cip0206` (`fixtures/pq/README.md` has their
  * provenance).
  */
object Cip0206Vectors:
  final case class Encoding(
      description: String,
      algId: Int,
      kind: Int,
      bodyLength: Int,
      bytes: Bytes
  )
  final case class Rejection(description: String, bytes: Bytes)

  /** `expected`: `Some` of the builtin's result, `None` where evaluation fails. */
  final case class Verification(
      description: String,
      builtin: String,
      publicKey: Bytes,
      message: Bytes,
      signature: Bytes,
      expected: Option[Boolean]
  )

  private def orThrow[E, A](e: Either[E, A]): A =
    e.fold(error => throw new IllegalStateException(error.toString), identity)

  private val document: Json =
    orThrow(parser.parse(Files.readString(Path.of("fixtures/pq/cip0206/test-vectors.json"))))

  private def get[A: Decoder](j: Json, name: String): A = orThrow(j.hcursor.get[A](name))
  private def hex(j: Json, name: String): Bytes = orThrow(Bytes.fromHex(get[String](j, name)))

  val encoding: Vector[Encoding] = get[Vector[Json]](document, "encoding").map(j =>
    Encoding(
      get[String](j, "description"),
      get[Int](j, "algId"),
      get[Int](j, "kind"),
      get[Int](j, "bodyLength"),
      hex(j, "object")
    )
  )

  val rejection: Vector[Rejection] = get[Vector[Json]](document, "rejection").map(j =>
    Rejection(get[String](j, "description"), hex(j, "object"))
  )

  val verification: Vector[Verification] = get[Vector[Json]](document, "verification").map(j =>
    Verification(
      get[String](j, "description"),
      get[String](j, "builtin"),
      hex(j, "publicKey"),
      hex(j, "message"),
      hex(j, "signature"),
      get[Json](j, "expected").asBoolean
    )
  )
