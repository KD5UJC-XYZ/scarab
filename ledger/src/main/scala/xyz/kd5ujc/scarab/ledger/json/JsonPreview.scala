// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.json

import io.circe.{DecodingFailure, Json, JsonObject}
import scala.annotation.tailrec

/** A value read from a file, shown in a diagnostic: the start of its compact text, written with an
  * explicit stack. A file read as aeson reads it ([[AesonFile]]) may nest without a limit, and
  * circe's own printers (`noSpaces`, `toString`, a `DecodingFailure` 's `message`) recurse once per
  * level, so a diagnostic about such a value is written here instead.
  */
object JsonPreview:
  /** The length of a preview, as the diagnostics that show a value have cut it. */
  val Limit: Int = 80

  // the work of [[of]]: text to write, a value to write, or the members of a container left, read
  // lazily so that a wide container costs only the members written
  private enum Work:
    case Text(text: String)
    case Value(value: Json)
    case Items(items: LazyList[Json])
    case Fields(fields: JsonObject, keys: LazyList[String])

  /** The first `limit` characters of `json` 's compact text (circe's `noSpaces`): the whole text
    * when it is shorter. The walk stops once it has `limit` characters, and a string is escaped
    * only as far as its first `limit` characters, so a long, wide or deep value costs no more than
    * its first characters.
    */
  def of(json: Json, limit: Int = Limit): String =
    // the first `limit` characters of a string's escaped text are those of its first `limit`
    // characters': each character escapes to one or more
    def quoted(text: String) = Json.fromString(text.take(limit)).noSpaces
    // a value's text, or its container's brackets around the members left to write
    def expand(value: Json): List[Work] = value.fold(
      List(Work.Text("null")),
      b => List(Work.Text(b.toString)),
      n => List(Work.Text(n.toString)),
      s => List(Work.Text(quoted(s))),
      a => List(Work.Text("["), Work.Items(LazyList.from(a)), Work.Text("]")),
      o => List(Work.Text("{"), Work.Fields(o, LazyList.from(o.keys)), Work.Text("}"))
    )
    // each text is cut to what the preview has room for before it is kept, so a long number's
    // digits past the limit are never copied
    @tailrec def loop(todo: List[Work], written: Vector[String], length: Int): String =
      if length >= limit then written.mkString
      else
        todo match
          case Nil => written.mkString
          case Work.Text(text) :: rest =>
            val kept = text.take(limit - length)
            loop(rest, written :+ kept, length + kept.length)
          case Work.Items(items) :: rest =>
            items match
              case item #:: others =>
                val comma = Option.when(others.nonEmpty)(Work.Text(",")).toList
                loop(Work.Value(item) :: comma ::: Work.Items(others) :: rest, written, length)
              case _ => loop(rest, written, length)
          case Work.Fields(fields, keys) :: rest =>
            keys match
              case key #:: others =>
                val comma = Option.when(others.nonEmpty)(Work.Text(",")).toList
                val value = fields(key).map(Work.Value(_)).toList
                loop(
                  Work.Text(quoted(key) + ":") :: value ::: comma ::: Work.Fields(fields, others) ::
                    rest,
                  written,
                  length
                )
              case _ => loop(rest, written, length)
          case Work.Value(value) :: rest =>
            loop(expand(value) ::: rest, written, length)
    loop(List(Work.Value(json)), Vector.empty, 0)

  /** A `DecodingFailure` 's `message` with the value it found shown by [[of]]: circe 0.14's text
    * for a missing field and a custom reason, and for a value of the wrong type its sentence with
    * the value's first [[Limit]] characters, not the whole of it.
    */
  def failure(e: DecodingFailure): String = e.reason match
    case DecodingFailure.Reason.WrongTypeExpectation(expected, value) =>
      s"Got value '${of(value)}' with wrong type, expecting $expected"
    case DecodingFailure.Reason.MissingField | DecodingFailure.Reason.CustomReason(_) => e.message
