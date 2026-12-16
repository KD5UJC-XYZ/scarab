// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.json

import io.circe.{Json, parser}
import java.nio.file.{Files, Path}
import java.util.zip.GZIPInputStream
import munit.FunSuite
import scala.annotation.tailrec
import scala.util.Using
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.PreprodDeepTx

class NativeJsonSuite extends FunSuite:
  private def field[A: io.circe.Decoder](j: Json, name: String): A =
    j.hcursor.get[A](name).fold(e => fail(e.message), identity)

  private enum Work:
    case Visit(value: JsonValue)
    case Key(value: String)

  private def valueEvents(value: JsonValue): Vector[Json] =
    def row(tag: String, values: Json*): Json = Json.arr((Json.fromString(tag) +: values)*)
    @tailrec def walk(todo: List[Work], acc: List[Json]): Vector[Json] = todo match
      case Nil                   => acc.reverse.toVector
      case Work.Key(key) :: rest => walk(rest, row("key", Json.fromString(key)) :: acc)
      case Work.Visit(value) :: rest =>
        val (event, children) = value match
          case JsonValue.Null    => (row("null"), Nil)
          case JsonValue.Bool(b) => (row("bool", Json.fromBoolean(b)), Nil)
          // The stored representation, neither wrapped nor normalized here.
          case JsonValue.Number(n) =>
            (
              row(
                "number",
                Json.fromString(n.coefficient.toString),
                Json.fromString(n.base10Exponent.toString)
              ),
              Nil
            )
          case JsonValue.String(text) => (row("string", Json.fromString(text.asString)), Nil)
          case JsonValue.Array(items) =>
            (row("array", Json.fromInt(items.size)), items.toList.map(Work.Visit.apply))
          case JsonValue.Object(fields) =>
            // Iteration is observed directly; sorting here would conceal a product ordering error.
            (
              row("object", Json.fromInt(fields.size)),
              fields.toVector.toList.flatMap((key, v) =>
                List(Work.Key(key.text.asString), Work.Visit(v))
              )
            )
        walk(children ::: rest, event :: acc)
    walk(List(Work.Visit(value)), Nil)

  private val cases = Using.resource(
    new GZIPInputStream(
      Files.newInputStream(Path.of("fixtures/reference/native-json/cases.jsonl.gz"))
    )
  ) { in =>
    new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8)
      .split("\n")
      .toVector
      .filter(_.nonEmpty)
      .map(line => parser.parse(line).fold(e => fail(e.message), identity))
  }

  cases.foreach { c =>
    test(field[String](c, "name")) {
      val raw = Bytes.fromHex(field[String](c, "inputHex")).fold(e => fail(e.toString), identity)
      val native = field[Json](c, "native")
      val result = PreprodDeepTx.onSmallStack(NativeJson.decodeStrict(raw).map(valueEvents))
      assertEquals(result.isRight, field[Boolean](native, "accepted"))
      result match
        case Right(events) => assertEquals(events, field[Vector[Json]](native, "events"))
        case Left(error)   => assertEquals(error.message, field[String](native, "error"))
    }
  }

  private enum CirceWork:
    case Visit(value: Json)
    case Key(value: String)

  /** The events of `valueEvents` from a circe value that [[AesonFile.toCirce]] built: a number's
    * coefficient and exponent are those its text reads back to, as [[FromJson.scientific]] reads
    * them, and an object's keys are in the order circe holds them. circe's printer recurses, so the
    * walk keeps its own stack.
    */
  private def circeEvents(value: Json): Vector[Json] =
    def row(tag: String, values: Json*): Json = Json.arr((Json.fromString(tag) +: values)*)
    @tailrec def walk(todo: List[CirceWork], acc: List[Json]): Vector[Json] = todo match
      case Nil                        => acc.reverse.toVector
      case CirceWork.Key(key) :: rest => walk(rest, row("key", Json.fromString(key)) :: acc)
      case CirceWork.Visit(v) :: rest =>
        val (event, children) = v.fold(
          (row("null"), Nil),
          b => (row("bool", Json.fromBoolean(b)), Nil),
          n =>
            FromJson.scientific(Json.fromJsonNumber(n)) match
              case Right(s) =>
                val shown = (s.coefficient.toString, s.base10Exponent.toString)
                (row("number", Json.fromString(shown._1), Json.fromString(shown._2)), Nil)
              case Left(e) => fail(e.message)
          ,
          text => (row("string", Json.fromString(text)), Nil),
          items =>
            (row("array", Json.fromInt(items.size)), items.toList.map(CirceWork.Visit.apply)),
          fields =>
            (
              row("object", Json.fromInt(fields.size)),
              fields.toList.flatMap((k, x) => List(CirceWork.Key(k), CirceWork.Visit(x)))
            )
        )
        walk(children ::: rest, event :: acc)
    walk(List(CirceWork.Visit(value)), Nil)

  // Every case read as a file is read ([[AesonFile]]): accepted and refused as the reference does,
  // and an accepted value handed to circe with every coefficient, exponent and key order kept; on
  // a small stack, as the deep cases need.
  cases.foreach { c =>
    test(s"${field[String](c, "name")} as a file") {
      val raw = Bytes.fromHex(field[String](c, "inputHex")).fold(e => fail(e.toString), identity)
      val native = field[Json](c, "native")
      val result = PreprodDeepTx.onSmallStack(
        AesonFile.read(raw).flatMap(r => r.finish(r.json)).map(circeEvents)
      )
      result match
        case Right(events) =>
          assert(field[Boolean](native, "accepted"))
          assertEquals(events, field[Vector[Json]](native, "events"))
        case Left(error) =>
          assert(!field[Boolean](native, "accepted"))
          assertEquals(error.message, field[String](native, "error"))
    }
  }
