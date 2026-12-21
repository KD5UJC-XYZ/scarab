// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.cardanoconfig

import java.nio.file.{Files, Path}
import munit.FunSuite
import scala.jdk.CollectionConverters.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.json.{JsonKey, JsonObject, JsonValue, NativeJson}

/** Every case of `fixtures/reference/cardano-config-resolve`: a configuration file and a command
  * line run through `cardano-node config resolve` of the 11.2.4 release binary. Its documents are
  * those of `fixtures/reference/cardano-config-migrate` (cardano-config's examples and
  * cardano-node's configurations, by name), the repository's files, and `all-sections` with one
  * property changed.
  */
class ResolveSuite extends FunSuite:
  private def parse(bytes: Array[Byte]): JsonValue =
    NativeJson.decodeStrict(Bytes.fromArray(bytes)).fold(e => fail(e.message), identity)

  private def jsonl(path: Path): List[JsonValue] =
    Files.readAllLines(path).asScala.toList.map(line => parse(line.getBytes("UTF-8")))

  private def field(value: JsonValue, name: String): Option[JsonValue] = value match
    case JsonValue.Object(fields) => fields.get(JsonKey.fromString(name))
    case _                        => None

  private def required(value: JsonValue, name: String): JsonValue =
    field(value, name).getOrElse(fail(s"no $name in $value"))

  private def text(value: JsonValue): String = value match
    case JsonValue.String(t) => t.asString
    case other               => fail(s"not a string: $other")

  private def lines(value: JsonValue): List[String] = value match
    case JsonValue.Array(items) => items.toList.map(text)
    case other                  => fail(s"not a list of lines: $other")

  private val cases = jsonl(
    Path.of("fixtures", "reference", "cardano-config-resolve", "cases.jsonl")
  )

  private val documents: Map[String, JsonValue] =
    jsonl(Path.of("fixtures", "reference", "cardano-config-migrate", "cases.jsonl")).flatMap { c =>
      field(c, "input").map(text(required(c, "name")) -> _)
    }.toMap

  /** The document of a case: by the name it has in the migrate corpus, by the repository path, or
    * `all-sections` with its mutation.
    */
  private def document(c: JsonValue): JsonValue =
    val name = text(required(c, "name"))
    name.split('/').toList match
      case "repository" :: _ =>
        parse(
          Files.readAllBytes(
            Path.of(name.stripPrefix("repository/").split('/').dropRight(1).mkString("/"))
          )
        )
      case "override" :: base :: _ => documents(s"examples/$base")
      case "mutation" :: _ =>
        val m = required(c, "mutation")
        val (section, property) = (
          JsonKey.fromString(text(required(m, "section"))),
          JsonKey.fromString(text(required(m, "property")))
        )
        documents("examples/all-sections") match
          case JsonValue.Object(top) =>
            val JsonValue.Object(configuration) = top.get(Migrate.ConfigurationKey).get: @unchecked
            val sectionFields = configuration.get(section) match
              case Some(JsonValue.Object(s)) => s
              case _                         => JsonObject.empty
            val changed = configuration.updated(
              section,
              JsonValue.Object(sectionFields.updated(property, required(m, "value")))
            )
            JsonValue.Object(top.updated(Migrate.ConfigurationKey, JsonValue.Object(changed)))
          case other => fail(s"all-sections is not an object: $other")
      case group :: base :: _ => documents(s"$group/$base")
      case _                  => fail(s"no document for $name")

  /** The sections of the document as the reader reads them, or the reader's or a section's refusal.
    */
  private def readSections(c: JsonValue): Either[String, Sections.FromFile] =
    ConfigFile.read(Some(s"/w/${text(required(c, "config"))}"), document(c)) match
      case Left(error) => Left(error.message)
      case Right((envelope, _)) =>
        envelope.configuration match
          case JsonValue.Object(configuration) => Sections.read(configuration).left.map(_.message)
          case other => fail(s"a configuration that is not an object: $other")

  // A refusal after the sections are read: of resolution; about a file the configuration names (a
  // genesis file, which the error names in place of the main configuration file, or a genesis file's
  // injection, at its key); of the node's own parser, which `config resolve` runs on a legacy file
  // after cardano-config's; or of the command line.
  private def refusedLater(stderr: List[String]): Boolean =
    stderr.headOption.exists(header =>
      header.startsWith("The configuration is inconsistent") ||
        header.startsWith("AesonException ") ||
        header.startsWith("Missing: ") ||
        (header.startsWith("Error parsing the cardano-node configuration (section ") &&
          (!header.endsWith(" in the main configuration file:") ||
            stderr.lift(1).exists(_.startsWith("  Error in $.ShelleyGenesisFile: extraConfig."))))
    )

  test("sections: every document is read, or refused, as config resolve reads or refuses it") {
    val verdicts = cases.map { c =>
      val name = text(required(c, "name"))
      val stderr = lines(required(c, "stderr")).filterNot(_.startsWith("Warning: "))
      readSections(c) match
        case Left(message) =>
          val ours = message.split("\n", -1).toList
          Either.cond(
            ours == stderr.take(ours.length),
            true,
            s"$name:\n  ours: ${ours.mkString(" | ")}\n  release: ${stderr.take(ours.length).mkString(" | ")}"
          )
        case Right(_) =>
          val ok = field(c, "resolved").exists(_ != JsonValue.Null) || refusedLater(stderr)
          Either.cond(
            ok,
            false,
            s"$name: read here, refused by the release: ${stderr.take(3).mkString(" | ")}"
          )
    }
    val differing = verdicts.collect { case Left(d) => d }
    assert(differing.isEmpty, s"${differing.size} differ:\n${differing.take(25).mkString("\n")}")
    assert(verdicts.count(_ == Right(true)) >= 400, verdicts.count(_ == Right(true)))
  }
