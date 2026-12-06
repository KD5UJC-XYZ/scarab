// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import scala.jdk.CollectionConverters.*
import munit.Assertions

/** What the recordings of judgments made by deleted code share (`fixtures/pre-conway-flat-blocks`,
  * `fixtures/pre-conway-flat-rules`, #85): the digest of a cell, the canonical text of a value, and
  * the reading of a recording's rows.
  */
object FlatRecording:
  /** The first 16 hex digits of the SHA-256 of `bytes`. */
  def digest(bytes: Array[Byte]): String =
    java.security.MessageDigest
      .getInstance("SHA-256")
      .digest(bytes)
      .take(8)
      .map(b => f"${b & 0xff}%02x")
      .mkString

  /** The digest of `text` 's UTF-8 bytes. */
  def digest(text: String): String = digest(text.getBytes(StandardCharsets.UTF_8))

  /** `a` as text that two equal values share however their maps and sets were built, and that tells
    * any two unequal ones apart: every piece is self-delimiting, a leaf its text's length, `:` and
    * the text, a collection its kind, its size and its elements (a map's entries and a set's
    * elements sorted by their text, as the persisted encoders sort them; a sequence, a `Chain` and
    * an array in their order), a case class its name and its fields. A script with its context
    * (`PlutusWithContext`) is the request the evaluator is given (`PlutusWithContext.evalRequest`:
    * the script, its arguments as data, the cost model and the budget) and the script hash it
    * carries (`plutusRunnableScriptHash`, which the reference's `Eq` compares). A leaf's text is
    * its `toString`, which must not be `Object` 's (a class and an identity hash). Recursive over
    * the value's nesting, which the recorded values keep shallow.
    */
  def canonical(a: Any): String = a match
    case m: scala.collection.Map[?, ?] =>
      m.iterator
        .map((k, v) => s"${canonical(k)}${canonical(v)}")
        .toVector
        .sorted
        .mkString(s"M${m.size}{", "", "}")
    case xs: scala.collection.Set[?] =>
      xs.iterator.map(canonical).toVector.sorted.mkString(s"S${xs.size}{", "", "}")
    case xs: Iterable[?] =>
      val all = xs.iterator.map(canonical).toVector
      all.mkString(s"L${all.size}[", "", "]")
    case xs: cats.data.Chain[?] =>
      val all = xs.iterator.map(canonical).toVector
      all.mkString(s"L${all.size}[", "", "]")
    case xs: Array[?] => xs.iterator.map(canonical).mkString(s"L${xs.length}[", "", "]")
    case pwc: xyz.kd5ujc.scarab.ledger.era.PlutusWithContext =>
      s"W${canonical(xyz.kd5ujc.scarab.ledger.era.PlutusWithContext.evalRequest(pwc))}" +
        canonical(pwc.pwcScript.plutusRunnableScriptHash)
    case p: Product if p.productArity > 0 =>
      p.productIterator
        .map(canonical)
        .mkString(s"P${leaf(p.productPrefix)}${p.productArity}(", "", ")")
    case null  => "N"
    case other =>
      // a value whose text is `Object.toString` 's, its class and identity hash, is no content: two
      // runs would differ, and equal values too
      val text = other.toString
      if text == s"${other.getClass.getName}@${Integer.toHexString(other.hashCode)}"
      then Assertions.fail(s"no canonical text: an instance of ${other.getClass.getName}")
      leaf(text)

  /** A text that delimits itself: its length, `:` and the text. */
  private def leaf(text: String): String = s"${text.length}:$text"

  /** The canonical text the flat block recordings were made with
    * (`fixtures/pre-conway-flat-blocks`, frozen with them): pieces joined by commas, a leaf by its
    * `toString`.
    */
  def canonicalOfBlocks(a: Any): String = a match
    case m: scala.collection.Map[?, ?] =>
      m.iterator
        .map((k, v) => s"${canonicalOfBlocks(k)}->${canonicalOfBlocks(v)}")
        .toVector
        .sorted
        .mkString("{", ",", "}")
    case xs: scala.collection.Set[?] =>
      xs.iterator.map(canonicalOfBlocks).toVector.sorted.mkString("#{", ",", "}")
    case xs: Iterable[?]        => xs.iterator.map(canonicalOfBlocks).mkString("[", ",", "]")
    case xs: cats.data.Chain[?] => xs.iterator.map(canonicalOfBlocks).mkString("[", ",", "]")
    case xs: Array[?]           => xs.iterator.map(canonicalOfBlocks).mkString("[", ",", "]")
    case p: Product if p.productArity > 0 =>
      p.productIterator.map(canonicalOfBlocks).mkString(s"${p.productPrefix}(", ",", ")")
    case null => "null"
    case other =>
      val text = other.toString
      if text == s"${other.getClass.getName}@${Integer.toHexString(other.hashCode)}"
      then Assertions.fail(s"no canonical text: an instance of ${other.getClass.getName}")
      text

  /** The cell of a value: the digest of its canonical text. */
  def cell(a: Any): String = digest(canonical(a))

  private def lines(dir: Path, name: String): Vector[io.circe.Json] =
    Files
      .readAllLines(dir.resolve(name))
      .asScala
      .toVector
      .filter(_.nonEmpty)
      .map(l => io.circe.parser.parse(l).fold(e => Assertions.fail(s"$name: $e"), identity))

  private def field(name: String, j: io.circe.Json, key: String): String =
    j.hcursor.get[String](key).fold(e => Assertions.fail(s"$name: $key, $e"), identity)

  /** The rows of the recording `name` in `dir`: each case's cells, failing the test where a case
    * occurs twice.
    */
  def recorded(dir: Path, name: String): Map[String, Vector[String]] =
    val rows = lines(dir, name).map(j => field(name, j, "case") -> field(name, j, "r"))
    val ids = rows.map(_._1)
    val twice = ids.diff(ids.distinct).distinct
    if twice.nonEmpty then Assertions.fail(s"$name: a case more than once: $twice")
    rows.toMap.map((k, v) => k -> v.split(' ').toVector)

/** A suite whose judgments are held to a recording of what deleted code judged ([[FlatRecording]]):
  * each test that judges is a [[recordedTest]], which takes the cells of every judgment it makes
  * ([[recordedAs]]), in order, and holds them, and the cases it judged, to the recording's rows of
  * that test, every row of the test judged once more.
  */
trait FlatRecorded extends munit.FunSuite:
  /** The directory of the recording. */
  protected def recordingDir: Path

  /** The recording's file name in [[recordingDir]]. */
  protected def recordingName: String

  /** Where the recording is written instead of held to, while the deleted code is still there. */
  protected def recordingTo: Option[Path] = None

  private lazy val expected: Map[String, Vector[String]] =
    if recordingTo.isDefined then Map.empty
    else FlatRecording.recorded(recordingDir, recordingName)

  private val current = scala.util.DynamicVariable[Option[String]](None)
  private val registered = java.util.concurrent.ConcurrentLinkedQueue[String]()
  private val passed = java.util.concurrent.ConcurrentLinkedQueue[String]()
  private val judgments =
    java.util.concurrent.ConcurrentLinkedQueue[(String, String, Vector[String])]()

  // every test of the recording is one of the suite's: a recorded test removed leaves its rows
  // unchecked, which this refuses
  test("every test the recording holds is one of the suite's") {
    if recordingTo.isEmpty then
      val tags = expected.keySet.map(_.takeWhile(_ != '|'))
      assertEquals(
        tags -- registered.asScala.toSet,
        Set.empty[String],
        "recorded tests no test runs"
      )
      assert(tags.nonEmpty, "an empty recording")
  }

  /** A test named `title` whose judgments are held to the recording's rows of `name`, a short tag
    * of the test's own that its title's wording does not change.
    */
  protected def recordedTest(name: String, title: String)(body: => Any)(using
      munit.Location
  ): Unit =
    val _ = registered.add(name)
    test(title) {
      current.withValue(Some(name)) {
        val _ = body
      }
      val mine = judgments.asScala.filter(_._1 == name).toVector
      // a recorded test that judges nothing holds nothing: it fails, recording or not
      assert(mine.nonEmpty, s"$name: no case judged")
      if recordingTo.isEmpty then
        val recorded = expected.filter(_._1.startsWith(s"$name|"))
        assertEquals(mine.map(_._2).toSet, recorded.keySet, s"$name: the cases judged")
        assert(recorded.nonEmpty, s"$name: no recorded case")
      // only a test that passed whole, its comparisons with the deleted code among them, is written
      val _ = passed.add(name)
    }

  /** The cells `cells` of the judgment of the case `key` in the running [[recordedTest]], the `n`
    * th of that key in it: held to the recording's, or kept for it when recording.
    */
  protected def recordedAs(key: String, cells: Vector[String]): Unit =
    group.value match
      case Some(buffer) => buffer += s"$key=${cells.mkString(",")}"
      case None         => recordedRow(key, cells)

  private val group =
    scala.util.DynamicVariable[Option[scala.collection.mutable.ArrayBuffer[String]]](None)

  /** `body`, whose judgments ([[recordedAs]]) are held as one row of the case `key`: `G`, their
    * number, `:` and the digest of their keys and cells in order, for a sweep whose judgments would
    * be too many rows.
    */
  protected def recordedGroup[A](key: String)(body: => A): A =
    val buffer = scala.collection.mutable.ArrayBuffer.empty[String]
    val a = group.withValue(Some(buffer))(body)
    recordedRow(key, Vector(s"G${buffer.size}:${FlatRecording.digest(buffer.mkString("\n"))}"))
    a

  private def recordedRow(key: String, cells: Vector[String]): Unit =
    val name = current.value.getOrElse(fail(s"$key: judged outside a recorded test"))
    val sameKey = judgments.asScala.count(j => j._1 == name && j._2.startsWith(s"$name|$key#"))
    val id = s"$name|$key#$sameKey"
    val _ = judgments.add((name, id, cells))
    if recordingTo.isEmpty then
      assertEquals(
        cells,
        expected.getOrElse(id, fail(s"$id: not recorded")),
        s"$id: the recorded judgment"
      )

  override def afterAll(): Unit =
    // a recording is written only where every recorded test passed: a row of a failed test, or of
    // a run that stopped, never reaches it
    val all = registered.asScala.toSet
    recordingTo.filter(_ => all.nonEmpty && all.subsetOf(passed.asScala.toSet)).foreach { dir =>
      val rows = judgments.asScala.toVector
        .map((_, id, cells) => (id, cells))
        .sortBy(_._1)
        .map((id, cells) =>
          io.circe.Json
            .obj(
              "case" -> io.circe.Json.fromString(id),
              "r" -> io.circe.Json.fromString(cells.mkString(" "))
            )
            .noSpaces
        )
      val _ = Files.createDirectories(dir)
      val _ = Files.write(dir.resolve(recordingName), (rows.mkString("\n") + "\n").getBytes)
    }
    super.afterAll()

/** A [[FlatRecorded]] suite of `fixtures/pre-conway-flat-rules`, the judgments of the flat
  * transaction rules (`rules.ShelleyLedger` and below) recorded before they were deleted; recorded
  * anew where the system property `scarab.record.flat.rules` or the environment variable
  * `SCARAB_RECORD_FLAT_RULES` names a directory.
  */
trait FlatRulesRecorded extends FlatRecorded:
  protected def recordingDir: Path = Path.of("fixtures/pre-conway-flat-rules")
  override protected def recordingTo: Option[Path] =
    sys.props
      .get("scarab.record.flat.rules")
      .orElse(sys.env.get("SCARAB_RECORD_FLAT_RULES"))
      .filter(_.nonEmpty)
      .map(Path.of(_))
