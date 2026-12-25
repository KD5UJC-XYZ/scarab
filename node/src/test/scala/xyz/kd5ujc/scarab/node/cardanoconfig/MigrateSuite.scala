// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.cardanoconfig

import java.nio.file.{Files, Path}
import munit.FunSuite
import scala.jdk.CollectionConverters.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.PreprodDeepTx
import xyz.kd5ujc.scarab.ledger.json.{JsonKey, JsonObject, JsonText, JsonValue, NativeJson}
import xyz.kd5ujc.scarab.node.cardanoconfig.ConfigFile.ConfigFileError

/** [[MigrateCases]] of the 11.2.4 release binary, which links cardano-config 2.2.3.0, over
  * `fixtures/reference/cardano-config-migrate`.
  */
class MigrateSuite extends MigrateCases(ConfigFormat.V2, "cardano-config-migrate")

/** [[MigrateCases]] of the 12.0.0 release binary, which links cardano-config 5.0.0.0, over
  * `fixtures/reference/cardano-config-migrate-12.0`.
  */
class Migrate12Suite extends MigrateCases(ConfigFormat.V5, "cardano-config-migrate-12.0")

/** Every case of `corpusName` under `fixtures/reference`: a document run through `cardano-node
  * config migrate -` of the release binary whose reader writes `format`. Where the binary migrated,
  * [[Migrate.migrate]] gives the same document and the same warnings, the lines it printed after
  * `Warning: `, and gives again what the binary gave on its own output. Where it refused, the
  * refusal is the same: a section not held inline and a `Version` that is not a positive integer in
  * the same words, and a version past the current one by the same check. The command's own text for
  * that version, and its closing line, are the command's, which the node does not have.
  */
abstract class MigrateCases(format: ConfigFormat, corpusName: String) extends FunSuite:
  private val corpus = Path.of("fixtures", "reference", corpusName, "cases.jsonl")

  private def parse(bytes: Array[Byte]): JsonValue =
    NativeJson.decodeStrict(Bytes.fromArray(bytes)).fold(e => fail(e.message), identity)

  private def field(value: JsonValue, name: String): Option[JsonValue] = value match
    case JsonValue.Object(fields) => fields.get(JsonKey.fromString(name))
    case _                        => None

  private def required(value: JsonValue, name: String): JsonValue =
    field(value, name).getOrElse(fail(s"no $name in $value"))

  private def lines(value: JsonValue): List[String] = value match
    case JsonValue.Array(items) =>
      items.toList.collect { case JsonValue.String(t) => t.asString }
    case other => fail(s"not a list of lines: $other")

  private def number(value: JsonValue): Long = value match
    case JsonValue.Number(n) => n.coefficient.toLong
    case other               => fail(s"not a number: $other")

  private def text(value: JsonValue): String = value match
    case JsonValue.String(t) => t.asString
    case other               => fail(s"not a string: $other")

  private val cases: List[JsonValue] =
    Files.readAllLines(corpus).asScala.toList.map(line => parse(line.getBytes("UTF-8")))

  private def input(c: JsonValue): JsonValue =
    field(c, "input").getOrElse(parse(Files.readAllBytes(Path.of(text(required(c, "file"))))))

  // The command's closing line after a document it migrated.
  private val closing =
    s"Migrated to format version ${format.version}. Run `cardano-config resolve --config <file>` to check that it parses."

  private def migrated(document: JsonValue, expected: JsonValue, stderr: List[String])(using
      munit.Location
  ): Unit =
    assertEquals(stderr.lastOption, Some(closing))
    Migrate.migrate(format, document) match
      case Right((output, warnings)) =>
        assertEquals(output, expected)
        assertEquals(warnings.toList.map(w => s"Warning: ${w.message}"), stderr.init)
      case Left(error) => fail(s"refused: ${error.message}")

  // `config resolve` runs cardano-config's reader first: a refusal of the reader's first steps opens its
  // standard error, and so do the warnings when the reader read the whole file. A failure of a section (or of a
  // genesis file it names) or of the tracing file comes later in the reader and prints no warning; any other
  // refusal is one of the steps ported here, which must have refused too.
  private val readerWarningForms: List[String] = List(
    "Warning: unrecognised configuration key(s)",
    "Warning: the configuration was not in the current canonical format",
    "Warning: the configuration is format version",
    "Warning: both the old key",
    "Warning: the key \""
  )

  private def readAsResolved(name: String, document: JsonValue, resolved: JsonValue): Boolean =
    val stderr = lines(required(resolved, "stderr"))
    val config = text(required(resolved, "config"))
    ConfigFile.read(format, Some(config), document) match
      case Left(error) =>
        assertEquals(stderr.take(2), error.message.split('\n').toList, name)
        false
      case Right((_, warnings)) =>
        stderr.headOption match
          case Some(header)
              if header.startsWith("Error parsing the cardano-node configuration (section ") =>
            false
          case Some("YAML exception:") => false
          case Some(header) =>
            assert(
              !header.startsWith("Error parsing the cardano-node configuration"),
              s"$name: $header"
            )
            val shown = stderr.takeWhile(_.startsWith("Warning: "))
            assertEquals(
              shown.take(warnings.size),
              warnings.toList.map(w => s"Warning: ${w.message}"),
              name
            )
            // only resolution's own warnings (ConsistencyWarning) may follow the reader's
            shown
              .drop(warnings.size)
              .foreach(line => assert(!readerWarningForms.exists(line.startsWith), s"$name: $line"))
            true
          case None =>
            assert(warnings.isEmpty, s"$name: ${warnings.map(_.message)}")
            true

  test("config resolve: every case read as the reader reads it, the warnings of most compared") {
    val compared =
      cases.count(c => readAsResolved(text(required(c, "name")), input(c), required(c, "resolve")))
    assert(compared >= 25, compared)
  }

  test("the corpus holds every case its provenance records") {
    val provenance = parse(Files.readAllBytes(corpus.resolveSibling("provenance.json")))
    assertEquals(cases.size.toLong, number(required(provenance, "cases")))
    assert(cases.size >= 90, cases.size)
  }

  cases.foreach { c =>
    val name = text(required(c, "name"))
    test(s"migrate: $name") {
      val document = input(c)
      val stderr = lines(required(c, "stderr"))
      if number(required(c, "exit")) == 0 then
        val output = required(c, "output")
        migrated(document, output, stderr)
        val again = required(c, "again")
        assertEquals(number(required(again, "exit")), 0L)
        migrated(output, field(again, "output").getOrElse(output), lines(required(again, "stderr")))
      else
        val declared = ConfigFile.declaredFormatVersion(document)
        stderr match
          case List(line) if line.startsWith("the configuration is not held in one file:") =>
            assertEquals(Migrate.migrate(format, document).left.map(_.message), Left(line))
          case List(line) if line.startsWith("This configuration declares format version ") =>
            val version = declared.getOrElse(fail(s"refused: $declared"))
            assertEquals(
              line,
              s"This configuration declares format version $version, and this " +
                s"cardano-config writes version ${format.version}. Upgrade cardano-config to migrate it."
            )
            assertEquals(
              ConfigFile.migrateConfiguration(format, None, document).left.map(identity),
              Left(ConfigFileError.UnsupportedVersion(None, version, format))
            )
          case _ => assertEquals(declared.left.map(_.message), Left(stderr.mkString("\n")))
    }
  }

  private def key(name: String) = JsonKey.fromString(name)
  private def str(value: String) = JsonValue.String(JsonText.pack(value))
  private def obj(fields: (String, JsonValue)*) =
    JsonValue.Object(JsonObject.fromList(fields.map((k, v) => key(k) -> v)))

  // cardano-config test/Main.hs `migrationWarningCase` (288-318), for the warnings of reading a
  // file, which `migrate` alone does not raise.
  test(
    "reading: an older version is reported alone, a current one only when migrating changed it"
  ) {
    def warnings(document: JsonValue) =
      ConfigFile
        .read(format, Some("config.json"), document)
        .map(_._2.toList)
        .fold(e => fail(e.message), identity)
    val legacy = parse(Files.readAllBytes(Path.of("fixtures", "preview", "genesis", "config.json")))
    assert(warnings(legacy).contains(ConfigWarning.OutdatedFormatVersion(1, format.version)))
    assert(!warnings(legacy).contains(ConfigWarning.MigratedToCurrentFormat))
    val renamed = obj(
      "Version" -> JsonValue.Number(xyz.kd5ujc.scarab.ledger.json.Scientific(format.version, 0)),
      "Configuration" -> obj("LocalConnections" -> obj("EnableRpc" -> JsonValue.Bool(true)))
    )
    assertEquals(warnings(renamed), List(ConfigWarning.MigratedToCurrentFormat))
    val canonical = Migrate.migrate(format, renamed).fold(e => fail(e.message), _._1)
    assertEquals(warnings(canonical), Nil)
  }

  // cardano-config test/Main.hs `unrecognisedKeyCase` (264-278).
  test("reading: a key no parser recognises is reported in key order, the document still read") {
    val document = obj("Configuration" -> obj("Zeta" -> obj(), "DijsktraGenesisFile" -> str("x")))
    val (envelope, warnings) =
      ConfigFile.read(format, None, document).fold(e => fail(e.message), identity)
    // no Version: the legacy version 1, migrated in memory and reported first
    assertEquals(
      warnings.toList,
      List(
        ConfigWarning.OutdatedFormatVersion(1, format.version),
        ConfigWarning.UnrecognisedKeys(
          cats.data.NonEmptyList.of(key("DijsktraGenesisFile"), key("Zeta"))
        )
      )
    )
    assertEquals(envelope.version, format.version)
  }

  test("reading: a version past the current one is refused before migrating, naming the file") {
    val error = ConfigFile.read(
      format,
      Some("conf/node.json"),
      obj("Version" -> JsonValue.Number(xyz.kd5ujc.scarab.ledger.json.Scientific(99, 0)))
    )
    assertEquals(
      error.left.map(_.message),
      Left(
        "Error parsing the cardano-node configuration in conf/node.json:\n  Error in $.Version: " +
          s"unsupported configuration version: 99. This cardano-config writes version ${format.version}, so upgrade " +
          "cardano-config to read it."
      )
    )
  }

  // cardano-config test/Main.hs `minNodeVersionCase` (1063-1084).
  test("reading: MinNodeVersion is kept when a string, refused otherwise") {
    val kept = ConfigFile.read(format, None, obj("MinNodeVersion" -> str("10.5.0")))
    assertEquals(kept.map(_._1.minNodeVersion), Right(Some("10.5.0")))
    val refused = ConfigFile.read(format, None, obj("MinNodeVersion" -> JsonValue.Bool(true)))
    assertEquals(
      refused.left.map(_.message),
      Left(
        "Error parsing the cardano-node configuration in the main configuration file:\n" +
          "  Error in $.MinNodeVersion: invalid MinNodeVersion: expected a string"
      )
    )
  }

  test("a document nested past the stack migrates on a small stack") {
    val depth = 200000
    val deep = (1 to depth).foldLeft(JsonValue.Array(Vector.empty): JsonValue)((inner, i) =>
      if i % 2 == 0 then JsonValue.Array(Vector(inner)) else obj("EnableRpc" -> inner)
    )
    val document = obj("Extra" -> deep, "Network" -> obj("Deep" -> deep))
    val result = PreprodDeepTx.onSmallStack(Migrate.migrate(format, document))
    assert(result.isRight)
    val nested = (1 to depth).foldLeft(obj())((inner, _) => obj("a" -> inner, "b" -> str("x")))
    val merged = PreprodDeepTx.onSmallStack(Migrate.mergeValues(nested, nested))
    assertEquals(merged, nested)
  }
