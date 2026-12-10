// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.log

import java.time.Instant
import io.circe.Json
import io.circe.syntax.*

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
    * human format (`[time][host:namespace](Severity,thread) message`, hermod-tracing
    * `trace-dispatcher/src/Cardano/Logging/Formatter.hs` 188-212) without the host and the thread.
    * A string value is written as it is, any other value as compact JSON. A key with white space in
    * it (`current slot`, a field of the reference's `BlockFromFuture`) is written as a JSON string,
    * so that it is not read as two fields.
    */
  def human(line: Line, at: Instant): String =
    val fields =
      line.fields.map { (key, value) =>
        val name = if key.exists(_.isWhitespace) then Json.fromString(key).noSpaces else key
        s"$name=${value.asString.getOrElse(value.noSpaces)}"
      }
    (s"[$at][${line.kind.namespace}](${line.severity}) ${line.kind.name}" :: fields).mkString(" ")

  /** The reference's machine format, trace-dispatcher's `MachineFormat` line: `at`, `ns`, `data`,
    * `sev`, `thread` and `host` (hermod-tracing
    * `trace-dispatcher/src/Cardano/Logging/Formatter.hs`; the envelope cardano-node 2d43d1c5
    * `bench/trace-schemas/TraceMessage.schema.json` describes, which its evaluation tools read:
    * `locli`, and the Leios feasibility instruments). `ns` and the `kind` that starts `data` are
    * the reference's for a [[ReferenceName.Mirrored]] kind; a kind of Scarab's own is written under
    * `Scarab.<Area>.<Kind>`, its `data` its fields alone. `thread` is the JVM thread that writes
    * the line, where the reference writes its Haskell thread.
    */
  def cardano(line: Line, at: Instant, thread: Long, host: HostName): String =
    val (namespace, data) = ReferenceName.of(line.kind) match
      case ReferenceName.Mirrored(namespace, kind) =>
        (namespace, ("kind" -> kind.asJson) :: line.fields)
      case ReferenceName.Own => (ReferenceName.namespace(line.kind), line.fields)
    Json
      .obj(
        "at" -> at.toString.asJson,
        "ns" -> namespace.asJson,
        "data" -> Json.obj(data*),
        "sev" -> line.severity.toString.asJson,
        "thread" -> thread.toString.asJson,
        "host" -> host.show.asJson
      )
      .noSpaces

  def apply(format: Format, line: Line, at: Instant, thread: Long, host: HostName): String =
    format match
      case Format.Json    => json(line, at)
      case Format.Human   => human(line, at)
      case Format.Cardano => cardano(line, at, thread, host)

/** The host a line of the reference's format names: the machine's name, as trace-dispatcher takes
  * it from `getHostName`, or `unknown` where the name could not be read. Read once, when the log
  * opens with a sink in that format.
  */
enum HostName:
  case Named(name: String)
  case Unknown

  def show: String = this match
    case Named(name) => name
    case Unknown     => "unknown"
