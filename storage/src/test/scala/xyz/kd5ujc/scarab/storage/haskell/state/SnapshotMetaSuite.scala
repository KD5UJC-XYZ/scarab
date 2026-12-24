// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.storage.haskell.state

import cats.syntax.all.*
import io.circe.Json
import java.nio.charset.StandardCharsets.{ISO_8859_1, UTF_8}
import munit.FunSuite
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.json.NativeJson

class SnapshotMetaSuite extends FunSuite:
  private def parsed(text: String): Either[MetaError, SnapshotMeta] =
    SnapshotMeta.parse(Bytes.fromArray(text.getBytes(UTF_8)))

  private val valid = Json.obj(
    "backend" -> Json.fromString("utxohd-mem"),
    "checksum" -> Json.fromLong(0xffffffffL),
    "tablesCodecVersion" -> Json.fromInt(1)
  )
  private def changed(field: MetaField, value: Json): String =
    valid.mapObject(_.add(field.name, value)).noSpaces

  test("invalid JSON retains the parser failure") {
    parsed("{") match
      case Left(MetaError.JsonSyntax(cause)) => assert(cause.message.nonEmpty)
      case other                             => fail(s"expected a JSON syntax failure, got $other")
  }

  test("non-object roots retain the supplied JSON value") {
    Vector(Json.Null, Json.arr(), Json.True, Json.fromInt(1), Json.fromString("meta")).foreach {
      json =>
        assertEquals(parsed(json.noSpaces), Left(MetaError.ExpectedObject(json)))
    }
  }

  test("missing fields name the reference metadata field") {
    MetaField.values.foreach { field =>
      val text = valid.mapObject(_.remove(field.name)).noSpaces
      assertEquals(parsed(text), Left(MetaError.MissingField(field)))
    }
  }

  test("mistyped fields retain their field and original JSON value") {
    val cases = Vector(
      MetaField.Backend -> Vector(Json.Null, Json.True, Json.fromInt(1), Json.arr()),
      MetaField.Checksum -> Vector(
        Json.Null,
        Json.True,
        Json.fromString("1"),
        Json.fromBigDecimal(BigDecimal("1.5")),
        Json.arr()
      ),
      MetaField.TablesCodecVersion -> Vector(
        Json.Null,
        Json.False,
        Json.fromString("1"),
        Json.fromBigDecimal(BigDecimal("1.5")),
        Json.obj()
      )
    )
    cases.foreach { (field, values) =>
      values.foreach { json =>
        assertEquals(
          parsed(changed(field, json)),
          Left(MetaError.FieldTypeMismatch(field, json))
        )
      }
    }
  }

  test("range, backend and version failures remain distinct from field type failures") {
    for crc <- Vector(BigInt(-1), BigInt(1) << 32) do
      assertEquals(
        parsed(changed(MetaField.Checksum, Json.fromBigInt(crc))),
        Left(MetaError.BadChecksum(crc))
      )
    assertEquals(
      parsed(changed(MetaField.Backend, Json.fromString("rocks"))),
      Left(MetaError.UnknownBackend("rocks"))
    )
    for version <- Vector(BigInt(-1), BigInt(0), BigInt(2), BigInt(1) << 80) do
      assertEquals(
        parsed(changed(MetaField.TablesCodecVersion, Json.fromBigInt(version))),
        Left(MetaError.UnknownTablesCodecVersion(version))
      )
  }

  test("checksum boundaries and every named backend still parse and re-encode") {
    for backend <- SnapshotBackend.values; checksum <- Vector(0L, 0xffffffffL) do
      val meta = SnapshotMeta(backend, checksum, 1)
      val result = SnapshotMeta.encode(meta).flatMap(parsed)
      assertEquals(result, Right(meta))
  }

  test("failure precedence still follows backend, checksum, then tables version") {
    assertEquals(parsed("{}"), Left(MetaError.MissingField(MetaField.Backend)))
    assertEquals(
      parsed("""{"backend":"rocks"}"""),
      Left(MetaError.UnknownBackend("rocks"))
    )
    assertEquals(
      parsed("""{"backend":"utxohd-mem","checksum":-1}"""),
      Left(MetaError.BadChecksum(-1))
    )
  }

  test("field order, unknown fields and exact integral decimals keep their existing acceptance") {
    val input =
      """{"tablesCodecVersion":1.0,"extra":true,"checksum":4294967295.0,"backend":"utxohd-mem"}"""
    assertEquals(
      parsed(input),
      Right(SnapshotMeta(SnapshotBackend.InMemory, 0xffffffffL, 1))
    )
  }

  // aeson's `eitherDecode`, where circe's parser reads otherwise (#1831)
  test("of a repeated key the first value is read, as aeson reads it") {
    assertEquals(
      parsed(
        """{"backend":"utxohd-mem","backend":"rocks","checksum":7,"checksum":8,"tablesCodecVersion":1,"tablesCodecVersion":2}"""
      ),
      Right(SnapshotMeta(SnapshotBackend.InMemory, 7, 1))
    )
    assertEquals(
      parsed(
        """{"backend":"rocks","backend":"utxohd-mem","checksum":7,"tablesCodecVersion":1}"""
      ),
      Left(MetaError.UnknownBackend("rocks"))
    )
  }

  test("invalid UTF-8 is refused, in a field that is not read too") {
    val text =
      "{\"backend\":\"utxohd-mem\",\"checksum\":7,\"tablesCodecVersion\":1,\"x\":\"\u00e9\"}"
    assertEquals(parsed(text), Right(SnapshotMeta(SnapshotBackend.InMemory, 7, 1)))
    SnapshotMeta.parse(Bytes.fromArray(text.getBytes(ISO_8859_1))) match
      case Left(MetaError.JsonSyntax(NativeJson.DecodeError.Syntax(_))) => ()
      case other => fail(s"expected a JSON syntax failure, got $other")
  }

  test("input after the value is refused once the fields are read") {
    val text = valid.noSpaces
    assert(parsed(text + " \n").isRight)
    assertEquals(
      parsed(text + " x"),
      Left(MetaError.JsonSyntax(NativeJson.DecodeError.TrailingGarbage))
    )
    assertEquals(parsed("{} x"), Left(MetaError.MissingField(MetaField.Backend)))
  }

  test("a value nested as deep as its file is refused and shown on a small stack") {
    val deep = "[" * 200000 + "]" * 200000
    var shown = Vector.empty[String]
    val thread = new Thread(
      null,
      () =>
        shown = Vector(deep, s"""{"backend":$deep}""").map(
          parsed(_).fold(_.show, meta => fail(s"accepted: $meta"))
        ),
      "small-stack",
      256L * 1024
    )
    thread.start()
    thread.join()
    assertEquals(shown.size, 2)
    assert(shown.forall(text => text.contains("[[[") && text.length < 200), s"$shown")
  }
