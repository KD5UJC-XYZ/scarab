// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.json

import io.circe.{Json, JsonNumber}
import scala.annotation.tailrec
import xyz.kd5ujc.scarab.codec.Bytes

/** A JSON file read as the reference reads it with aeson's `eitherDecodeStrict`
  * (`Decoding.hs:48-53` in aeson 2.2.5.0 and 2.2.5.1) or `eitherDecode` (`:78-83`, the same grammar
  * over a lazy `ByteString`, `Decoding/ByteString/Lazy.hs`), for the readers written over circe's
  * `Json`. The bytes are read by [[NativeJson]], never by circe's parser, and the value is then
  * handed over as a circe `Json` (see [[toCirce]]).
  *
  * circe's parser reads some input otherwise (a repeated key's last value, invalid UTF-8 read as
  * U+FFFD, a refusal of deep nesting, among others), so a file the reference reads with aeson never
  * goes through it (REF-10, `scripts/check_json_readers.py`). The list of differences, with how it
  * was established, has its one home in `docs/compatibility/native-genesis-start.md` (section "JSON
  * files read as aeson reads them").
  */
object AesonFile:
  /** The value at the start of a file, before the typed decoder runs: the reference runs that
    * decoder (`ifromJSON`) between the parse and the check for trailing input, so a file with both
    * a typed fault and trailing input is refused for the typed fault. [[finish]] is that check.
    */
  final class Read private[AesonFile] (val json: Json, input: Bytes, end: Int):
    /** `bsSpace` (`Decoding.hs:51-52`, aeson 2.2.5.0 and 2.2.5.1): `a`, when only JSON whitespace
      * follows the value.
      */
    def finish[A](a: A): Either[NativeJson.DecodeError, A] =
      Either.cond(NativeJson.onlySpace(input, end), a, NativeJson.DecodeError.TrailingGarbage)

  /** The value at the start of `input`, read as `toResultValue (bsToTokens input)` reads it. */
  def read(input: Bytes): Either[NativeJson.DecodeError, Read] =
    NativeJson
      .parse(input)
      .left
      .map(NativeJson.DecodeError.Syntax(_))
      .map(parsed => Read(toCirce(parsed.value), input, parsed.end))

  /** `eitherDecodeStrict` at the type `decode` reads: the parse, then `decode`, then the check for
    * trailing input. A failure of the parse or of the check is `syntax` 's.
    */
  def decodeStrict[E, A](input: Bytes)(decode: Json => Either[E, A])(
      syntax: NativeJson.DecodeError => E
  ): Either[E, A] =
    read(input).left
      .map(syntax)
      .flatMap(r => decode(r.json).flatMap(a => r.finish(a).left.map(syntax)))

  /** A number's text that [[NativeJson]] reads back as exactly `n`, the same coefficient and the
    * same exponent: the coefficient, with the decimal point placed for a negative exponent down to
    * -1024 (`577 * 10^-4` is `0.0577`, as a genesis file writes it), else with the exponent written
    * out (`15e2`, `577e-3000000000`).
    */
  def numberText(n: Scientific): String =
    val e = n.base10Exponent
    if e == 0 then n.coefficient.toString
    else if e > 0 || e < -1024 then s"${n.coefficient}e$e"
    else
      val places = (-e).toInt
      val digits = n.coefficient.abs.toString
      val padded = "0" * (places + 1 - digits.length).max(0) + digits
      val (whole, fraction) = padded.splitAt(padded.length - places)
      (if n.coefficient < 0 then "-" else "") + whole + "." + fraction

  // The work of [[toCirce]]: a value to convert, or a container to build from the values
  // converted last.
  private enum Task:
    case Convert(value: JsonValue)
    case BuildArray(size: Int)
    case BuildObject(keys: Vector[String])

  /** aeson's `Value` as a circe `Json`: an object's fields in its `KeyMap` 's key order, a number
    * as [[numberText]]. Outside data nests without a limit, so the walk keeps an explicit stack.
    */
  def toCirce(value: JsonValue): Json =
    @tailrec def loop(todo: List[Task], done: List[Json]): Json = todo match
      case Nil => done.headOption.getOrElse(Json.Null)
      case Task.Convert(v) :: rest =>
        v match
          case JsonValue.Object(fields) =>
            val pairs = fields.toVector
            loop(
              pairs.map(p => Task.Convert(p._2)).toList :::
                Task.BuildObject(pairs.map(_._1.text.asString)) :: rest,
              done
            )
          case JsonValue.Array(items) =>
            loop(items.map(Task.Convert(_)).toList ::: Task.BuildArray(items.size) :: rest, done)
          case JsonValue.String(text) => loop(rest, Json.fromString(text.asString) :: done)
          case JsonValue.Number(n) =>
            loop(
              rest,
              Json.fromJsonNumber(JsonNumber.fromDecimalStringUnsafe(numberText(n))) :: done
            )
          case JsonValue.Bool(b) => loop(rest, Json.fromBoolean(b) :: done)
          case JsonValue.Null    => loop(rest, Json.Null :: done)
      case Task.BuildArray(size) :: rest =>
        val (items, others) = done.splitAt(size)
        loop(rest, Json.fromValues(items.reverse) :: others)
      case Task.BuildObject(keys) :: rest =>
        val (values, others) = done.splitAt(keys.size)
        loop(rest, Json.fromFields(keys.zip(values.reverse)) :: others)
    loop(List(Task.Convert(value)), Nil)
