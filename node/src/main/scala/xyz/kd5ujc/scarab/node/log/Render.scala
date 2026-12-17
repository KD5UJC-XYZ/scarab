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
    * A key or a string value with a control character in it (C0, DEL or C1: a newline, a carriage
    * return, the escape that starts a terminal sequence) is written through `show` too, so that a
    * control character in a text a peer chose (a handshake refusal's) can neither start a line of
    * its own nor reach the reader's terminal (#1153); a text with none is written as it is, Unicode
    * line separators included (#1825). `show` escapes every control character, so the line holds
    * none of them raw. The reference writes such a text through `show` as well: its human format
    * writes an event's `forHuman` (`Formatter.hs` 204-208), and the handshake's is the message
    * through `show` (ouroboros-network f4bf3dd0
    * `ouroboros-network/tracing/Ouroboros/Network/Tracing.hs` 69-70).
    */
  def human(line: Line, at: Instant): String =
    val fields =
      line.fields.map { (key, value) =>
        val name = written(key, c => c.isWhitespace || c.isControl)
        s"$name=${value.asString.fold(value.noSpaces)(written(_, _.isControl))}"
      }
    (s"[$at][${line.kind.namespace}](${line.severity}) ${line.kind.name}" :: fields).mkString(" ")

  /** `text` as it is, or, when it holds a character `splits` says would break the line into words
    * or lines, as base's `show` of a `String` writes it ([[HaskellShow.text]]).
    */
  private def written(text: String, splits: Char => Boolean): String =
    if text.exists(splits) then HaskellShow.text(text) else text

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
