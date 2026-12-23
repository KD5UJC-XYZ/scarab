// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.log

import java.time.Instant
import io.circe.Json
import io.circe.syntax.*
import xyz.kd5ujc.scarab.codec.HaskellShow

/** A [[Line]] as text, without the newline. */
object Render:
  /** One JSON object: `event`, `at`, then the event's fields in order. The scenarios
    * (`scripts/devnet`) and the run watchers parse these; the golden (`fixtures/log/golden.jsonl`)
    * keeps them byte for byte.
    */
  def json(line: Line, at: Instant): String =
    Json
      .obj(
        (("event" -> line.kind.name.asJson) +: ("at" -> at.toString.asJson) +: line.fields)*
      )
      .noSpaces

  /** For a person: `[time][namespace](Severity) event key=value ...`, after trace-dispatcher's
    * human format (`[time][host:namespace](Severity,thread) message`, hermod-tracing 3d7aeb85
    * `trace-dispatcher/src/Cardano/Logging/Formatter.hs` 182-216) without the host and the thread.
    * A string value is written as it is, any other value as compact JSON. A key with white space in
    * it (`current slot`, a field of the reference's `BlockFromFuture`) is written as Haskell's
    * `show` writes a string, quoted, so that it is not read as two fields.
    *
    * A key or a string value with a control character (`Cc`: C0, DEL or C1, such as a newline,
    * carriage return or escape), a Unicode format character (`Cf`, such as bidirectional overrides
    * and isolates U+202A–U+202E, U+2066–U+2069, or supplementary-plane tags), or a Unicode line or
    * paragraph separator (`Zl` U+2028, `Zp` U+2029) is written through `show` too, so that a text a
    * peer chose (a handshake refusal's) can neither start a line of its own, reorder what a viewer
    * shows, nor reach the reader's terminal (#1153, #1825). `show` escapes every control character
    * and every character above DEL, so no top-level field name or string value holds a control,
    * format or separator character raw; a string inside a non-string JSON value (an object or list)
    * uses compact JSON's own escaping. The reference writes such a text through `show` as well: its
    * human format writes an event's `forHuman` (`Formatter.hs` 204-208), and the handshake's is the
    * message through `show` (ouroboros-network f4bf3dd0
    * `ouroboros-network/tracing/Ouroboros/Network/Tracing.hs` 69-70, base 4.18.3.0 `GHC/Show.hs`
    * 375-376).
    */
  def human(line: Line, at: Instant): String =
    val fields =
      line.fields.map { (key, value) =>
        val name = written(key, cp => Character.isWhitespace(cp) || needsEscaping(cp))
        s"$name=${value.asString.fold(value.noSpaces)(humanValue)}"
      }
    (s"[$at][${line.kind.namespace}](${line.severity}) ${line.kind.name}" :: fields).mkString(" ")

  /** Whether a Unicode code point is a control (`Cc`), format (`Cf`, including bidirectional
    * overrides and isolates), line separator (`Zl`, U+2028) or paragraph separator (`Zp`, U+2029).
    */
  private def needsEscaping(cp: Int): Boolean =
    Character.getType(cp) match
      case Character.CONTROL | Character.FORMAT | Character.LINE_SEPARATOR |
          Character.PARAGRAPH_SEPARATOR =>
        true
      case _ => false

  /** `text` as it is, or, when it holds a code point `splits` says would break or reorder the line,
    * as base's `show` of a `String` writes it ([[HaskellShow.text]]). Operates on Unicode code
    * points so supplementary-plane format characters (`Cf`) are matched whole rather than as UTF-16
    * surrogates.
    */
  private def written(text: String, splits: Int => Boolean): String =
    if text.codePoints().anyMatch(splits(_)) then HaskellShow.text(text) else text

  /** A human-readable string value: `text` as it is, or quoted through [[HaskellShow.text]] when it
    * holds a control (`Cc`), format (`Cf`), line-separator (`Zl`) or paragraph-separator (`Zp`)
    * code point. Used by [[human]] and by [[LibraryLogs]]'s unrouted stderr fallback.
    */
  private[log] def humanValue(text: String): String = written(text, needsEscaping)

  /** The reference's machine format, trace-dispatcher's `MachineFormat` line: `at`, `ns`, `data`,
    * `sev`, `thread` and `host` (hermod-tracing trace-dispatcher-2.13.0, which cardano-node
    * 2d43d1c5 requires, `trace-dispatcher/src/Cardano/Logging/Formatter.hs` 136-156,
    * `machineFormatter'`; the envelope cardano-node 2d43d1c5
    * `bench/trace-schemas/TraceMessage.schema.json` describes, which its evaluation tools read:
    * `locli`, and the Leios feasibility instruments). `ns` and the `kind` that starts `data` are
    * the reference's for a [[ReferenceName.Mirrored]] kind; a kind of Scarab's own is written under
    * `Scarab.<Area>.<Kind>`, its `data` its fields alone. `at` and `thread` are read where the line
    * is emitted, as the reference reads them (a library's line and `cpuStarvation` where the log's
    * dispatcher runs it); `thread` is a JVM thread, which runs many fibers, where the reference's
    * is the Haskell thread that emitted the line (#1742).
    */
  def cardano(line: Line, at: Instant, thread: Long, host: HostName): String =
    val (namespace, data) = ReferenceName.of(line.kind) match
      case ReferenceName.Mirrored(namespace, kind) =>
        (namespace, ("kind" -> kind.asJson) :: line.fields)
      case ReferenceName.Own => (ReferenceName.namespace(line.kind), line.fields)
    Json
      .obj(
        "at" -> fractional(at).asJson,
        "ns" -> namespace.asJson,
        "data" -> Json.obj(data*),
        "sev" -> line.severity.toString.asJson,
        "thread" -> thread.toString.asJson,
        "host" -> host.show.asJson
      )
      .noSpaces

  /** `at` with a fraction of a second, which `Instant.toString` leaves out on a whole second. The
    * benchmarking team's specification of the format requires one, of microseconds at least
    * (cardano-node f96cc4d3 `bench/perf-observables-spec/perf-observables-spec.typ`, section 3).
    */
  private def fractional(at: Instant): String =
    if at.getNano == 0 then s"${at.toString.stripSuffix("Z")}.000000Z" else at.toString

  def apply(format: Format, line: Line, at: Instant, thread: Long, host: HostName): String =
    format match
      case Format.Json    => json(line, at)
      case Format.Human   => human(line, at)
      case Format.Cardano => cardano(line, at, thread, host)
