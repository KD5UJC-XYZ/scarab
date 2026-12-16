// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.json

import io.circe.{DecodingFailure, Json}
import scala.annotation.tailrec

/** A value read from a file, shown in a diagnostic: the start of its compact text, written with an
  * explicit stack. A file read as aeson reads it ([[AesonFile]]) may nest without a limit, and
  * circe's own printers (`noSpaces`, `toString`, a `DecodingFailure` 's `message`) recurse once per
  * level, so a diagnostic about such a value is written here instead.
  */
object JsonPreview:
  /** The length of a preview, as the diagnostics that show a value have cut it. */
  val Limit: Int = 80

  // the work of [[of]]: text to write, a value to write, or the members of a container left
  private enum Work:
    case Text(text: String)
    case Value(value: Json)
    case Items(items: List[Json])
    case Fields(fields: List[(String, Json)])

  /** The first `limit` characters of `json` 's compact text (circe's `noSpaces`): the whole text
    * when it is shorter. The walk stops once it has `limit` characters, so a long or deep value
    * costs no more than its first characters.
    */
  def of(json: Json, limit: Int = Limit): String =
    def quoted(text: String) = Json.fromString(text).noSpaces
    // a value's text, or its container's brackets around the members left to write
    def expand(value: Json): List[Work] = value.fold(
      List(Work.Text("null")),
      b => List(Work.Text(b.toString)),
      n => List(Work.Text(n.toString)),
      s => List(Work.Text(quoted(s))),
      a => List(Work.Text("["), Work.Items(a.toList), Work.Text("]")),
      o => List(Work.Text("{"), Work.Fields(o.toList), Work.Text("}"))
    )
    @tailrec def loop(todo: List[Work], written: Vector[String], length: Int): String =
      if length >= limit then written.mkString.take(limit)
      else
        todo match
          case Nil                      => written.mkString
          case Work.Text(text) :: rest  => loop(rest, written :+ text, length + text.length)
          case Work.Items(Nil) :: rest  => loop(rest, written, length)
          case Work.Fields(Nil) :: rest => loop(rest, written, length)
          case Work.Items(item :: items) :: rest =>
            val comma = Option.when(items.nonEmpty)(Work.Text(",")).toList
            loop(Work.Value(item) :: comma ::: Work.Items(items) :: rest, written, length)
          case Work.Fields((key, value) :: fields) :: rest =>
            val comma = Option.when(fields.nonEmpty)(Work.Text(",")).toList
            loop(
              Work.Text(quoted(key) + ":") :: Work.Value(value) :: comma ::: Work.Fields(fields) ::
                rest,
              written,
              length
            )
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
