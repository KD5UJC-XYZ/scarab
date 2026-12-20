// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.crypto.pq

import io.circe.{Decoder, Json, parser}
import java.nio.file.{Files, Path}
import xyz.kd5ujc.scarab.codec.Bytes

/** The CIP-0213 test vectors of `fixtures/pq/cip0213` (`fixtures/pq/README.md` has their
  * provenance).
  */
object Cip0213Vectors:
  /** The leaf scheme a case names, by its `scheme` string. */
  enum Leaf:
    case Ed25519, MlDsa44

  final case class Case(
      description: String,
      leaf: Leaf,
      depth: Int,
      period: Int,
      root: Bytes,
      message: Bytes,
      signature: Bytes,
      verifyPeriod: Int,
      expected: Boolean
  )

  private def orThrow[E, A](e: Either[E, A]): A =
    e.fold(error => throw new IllegalStateException(error.toString), identity)

  private val document: Json =
    orThrow(parser.parse(Files.readString(Path.of("fixtures/pq/cip0213/test-vectors.json"))))

  private def get[A: Decoder](j: Json, name: String): A = orThrow(j.hcursor.get[A](name))
  private def hex(j: Json, name: String): Bytes = orThrow(Bytes.fromHex(get[String](j, name)))

  private def leaf(name: String): Leaf = name match
    case "Ed25519"   => Leaf.Ed25519
    case "ML-DSA-44" => Leaf.MlDsa44
    case other       => throw new IllegalStateException(s"a scheme the suite does not know: $other")

  val masterSeed: Bytes = hex(document, "master_seed_hex")

  val cases: Vector[Case] = get[Vector[Json]](document, "cases").map(j =>
    Case(
      get[String](j, "description"),
      leaf(get[String](j, "scheme")),
      get[Int](j, "depth"),
      get[Int](j, "period"),
      hex(j, "root_vk_hex"),
      hex(j, "message_hex"),
      hex(j, "signature_hex"),
      get[Int](j, "verify_period"),
      get[Boolean](j, "expected")
    )
  )
