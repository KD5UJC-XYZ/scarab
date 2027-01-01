// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import scala.jdk.CollectionConverters.*
import munit.Assertions
import xyz.kd5ujc.scarab.protocol.{ReferenceBuild, StateLayout}

/** What the recordings of judgments made by deleted code share (`fixtures/pre-conway-flat-blocks`,
  * `fixtures/pre-conway-flat-rules`, #85): the digest of a cell, the canonical text of a value, and
  * the reading of a recording's rows.
  */
object FlatRecording:
  /** The builds the recordings hold judgments of: those there were when the flat rules were
    * deleted. A build that came later is held to the reference's own corpora instead.
    */
  val Builds: Vector[ReferenceBuild] =
    Vector(ReferenceBuild.Release11_1, ReferenceBuild.Release11_2, ReferenceBuild.Leios)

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
      val (arity, fields) = recordedFields(p)
      fields.map(canonical).mkString(s"P${leaf(p.productPrefix)}${arity}(", "", ")")
    case null => "N"
    case xs: cats.data.NonEmptyVector[?] =>
      val eraSummaries = xs.iterator.collect { case e: Horizon.Era => e }.size
      if eraSummaries == xs.length then
        // a past horizon's era summaries (`Horizon.eras`), as the recordings were made with: their
        // texts, each whole ([[whole]]), joined, which no two of them can run together, a case
        // class's text holding no ", " of its own; no text leaf reads as one ([[horizonLike]])
        def joined(text: Any => String) =
          xs.iterator.map(text).mkString("NonEmptyVector(", ", ", ")")
        if joined(whole) != xs.toString then
          Assertions.fail(s"no canonical text: a NonEmptyVector whose text is not its elements'")
        leaf(joined(asRecorded))
      else
        // any other, its elements' canonical texts in order, each delimiting itself
        xs.iterator.map(canonical).mkString(s"V${xs.length}[", "", "]")
    case text: String if horizonLike(text) =>
      Assertions.fail(s"no canonical text: a text that reads as a horizon's era summaries")
    case other => leaf(guarded(other))

  /** Whether `text` could be a past horizon's era summaries' leaf ([[canonical]]): a text leaf that
    * is refused, so that no text has the cell of a horizon's era summaries.
    */
  private def horizonLike(text: String): Boolean = text.startsWith("NonEmptyVector(")

  /** The text of a leaf, which must tell apart what its equality tells apart: a value of a class
    * not known to (`faithful`) is refused, so that a field its equality compares and its text
    * leaves out cannot pass unseen; a value whose text is `Object.toString` 's is no content at
    * all.
    */
  private def guarded(other: Any): String =
    if !faithful(other) then
      Assertions.fail(
        s"no canonical text known to be whole: an instance of ${other.getClass.getName}"
      )
    val text = other.toString
    if text == s"${other.getClass.getName}@${Integer.toHexString(other.hashCode)}"
    then Assertions.fail(s"no canonical text: an instance of ${other.getClass.getName}")
    text

  /** The text of an element of a `NonEmptyVector`, known to be whole: a case class's the default
    * rendering of its fields' whole texts (which a `toString` of its own fails), a leaf's its
    * guarded text.
    */
  private def whole(a: Any): String = a match
    case p: Product if p.productArity > 0 =>
      val text = p.productIterator.map(whole).mkString(s"${p.productPrefix}(", ",", ")")
      if text != p.toString then
        Assertions.fail(s"no canonical text: a ${p.productPrefix} whose text is not its fields'")
      text
    case other => guarded(other)

  /** The text [[whole]] gives, without the fields the recordings predate ([[recordedFields]]). */
  private def asRecorded(a: Any): String = a match
    case p: Product if p.productArity > 0 =>
      recordedFields(p)._2.map(asRecorded).mkString(s"${p.productPrefix}(", ",", ")")
    case other => guarded(other)

  /** The classes of a leaf whose text is known to hold every field its equality compares, each
    * checked by a pair of values unequal in one such field (`FlatRecordingSuite`): the JVM's
    * scalars and strings, the unit value (a passing check's, the one value of its type), an
    * enumeration's case and a case with no fields (its name), and the node's leaves listed here. A
    * `NonEmptyVector` (a past horizon's era summaries) is no leaf: its elements are checked one by
    * one ([[canonical]]).
    */
  val faithfulLeaves: Set[Class[?]] = Set(
    classOf[xyz.kd5ujc.scarab.codec.Bytes],
    classOf[xyz.kd5ujc.scarab.codec.Rational]
  )

  /** The classes of a leaf whose text is no content, by design: a script failure's cause, whose
    * term the cells leave out (the README of `fixtures/pre-conway-flat-rules` says so), as the flat
    * comparison compared a cause without its term; its equality is identity.
    */
  val contentFreeLeaves: Set[Class[?]] = Set(classOf[xyz.kd5ujc.scarab.uplc.cek.Cause])

  private def faithful(a: Any): Boolean = a match
    case _: String | _: Boolean | _: Int | _: Long | _: Short | _: Byte | _: Char | _: BigInt |
        _: java.math.BigInteger =>
      true
    case ()                                => true
    case _: java.lang.Enum[?]              => true
    case p: Product if p.productArity == 0 => true
    case other =>
      faithfulLeaves.contains(other.getClass) || contentFreeLeaves.contains(other.getClass)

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
      val (_, fields) = recordedFields(p)
      fields.map(canonicalOfBlocks).mkString(s"${p.productPrefix}(", ",", ")")
    case null => "null"
    case other =>
      val text = other.toString
      if text == s"${other.getClass.getName}@${Integer.toHexString(other.hashCode)}"
      then Assertions.fail(s"no canonical text: an instance of ${other.getClass.getName}")
      text

  /** Both sets of recordings predate W49. Omit its two new fields when empty, retaining the
    * recorded product arity and field order. A populated field still contributes its full value. A
    * past horizon's layout (#1002) is omitted where it is the 11.1 layout, the only one the
    * recordings were made in, and so are the Peras rounds of its eras (#1974) where they have none,
    * as no era before Dijkstra has.
    */
  private def recordedFields(p: Product): (Int, Iterator[Any]) =
    def without(name: String): (Int, Iterator[Any]) =
      (
        p.productArity - 1,
        p.productElementNames.zip(p.productIterator).collect {
          case (field, value) if field != name => value
        }
      )
    p match
      case ls: state.LedgerState[?] if ls.lastEbAnnouncement.isEmpty =>
        without("lastEbAnnouncement")
      case ps: state.PState if ps.blsKeyHashes.isEmpty     => without("blsKeyHashes")
      case h: Horizon if h.layout == StateLayout.Node11_1  => without("layout")
      case e: Horizon.Edge if e.nextPerasRound == 0        => without("nextPerasRound")
      case e: Horizon.Params if e.perasRoundLength.isEmpty => without("perasRoundLength")
      case _                                               => (p.productArity, p.productIterator)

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

/** A recording of judgments: the file `name` in `dir`, one row per judgment ([[FlatRecording]]). */
final case class Recording(dir: Path, name: String)

/** A suite whose judgments are held to a recording of what deleted code judged ([[FlatRecording]]):
  * each test that judges is a [[recordedTest]], which takes the cells of every judgment it makes
  * ([[recordedAs]]), in order, and holds them, and the cases it judged, to the recording's rows of
  * that test, every row of the test judged once more. A suite holds its tests to its own recording
  * ([[recording]]), or a test to another one ([[recordedTestIn]]); a test's tag is the suite's
  * whatever recording holds it.
  */
trait FlatRecorded extends munit.FunSuite:
  /** The directory of the recording. */
  protected def recordingDir: Path

  /** The recording's file name in [[recordingDir]]. */
  protected def recordingName: String

  /** The suite's own recording, of the tests [[recordedTest]] registers. */
  protected def recording: Recording = Recording(recordingDir, recordingName)

  /** Every recording the suite's tests are held to, declared apart from the tests: its own, and the
    * further ones [[recordedTestIn]] names. Each is read whole, so that a recording whose last test
    * was removed fails the suite rather than going unread.
    */
  protected def recordings: Vector[Recording] = Vector(recording)

  private val expected =
    scala.collection.concurrent.TrieMap.empty[Recording, Map[String, Vector[String]]]

  /** The rows of `r`, read once. */
  private def expectedOf(r: Recording): Map[String, Vector[String]] =
    expected.getOrElseUpdate(r, FlatRecording.recorded(r.dir, r.name))

  private val current = scala.util.DynamicVariable[Option[String]](None)
  private val registered = java.util.concurrent.ConcurrentLinkedQueue[(String, Recording)]()
  private val titles = java.util.concurrent.ConcurrentLinkedQueue[String]()

  /** The titles of the suite's recorded tests, in the order registered: each must pass run alone in
    * a suite of its own (`RecordedTestsAloneSuite`).
    */
  final def recordedTitles: Vector[String] = titles.asScala.toVector
  private val judgments =
    java.util.concurrent.ConcurrentLinkedQueue[(String, String, Vector[String])]()

  /** The recording of the tag `name`. */
  private def recordingOf(name: String): Recording =
    registered.asScala
      .collectFirst { case (`name`, r) => r }
      .getOrElse(fail(s"$name: no recorded test of that tag"))

  // every test of a recording is one of the suite's: a recorded test removed leaves its rows
  // unchecked, which this refuses; every recording the suite declares is read, even where no test
  // of it is registered, and a test held to one it does not declare fails
  test("every test the recording holds is one of the suite's") {
    val all = registered.asScala.toVector
    val undeclared = all.map(_._2).distinct.filterNot(recordings.contains)
    assertEquals(undeclared, Vector.empty[Recording], "recordings the suite does not declare")
    recordings.distinct.foreach { r =>
      val tags = expectedOf(r).keySet.map(_.takeWhile(_ != '|'))
      val mine = all.collect { case (name, `r`) => name }.toSet
      assertEquals(tags -- mine, Set.empty[String], s"${r.name}: recorded tests no test runs")
      assert(tags.nonEmpty, s"${r.name}: an empty recording")
    }
  }

  /** A test named `title` whose judgments are held to the rows of `name` in the suite's own
    * recording ([[recordedTestIn]]).
    */
  protected def recordedTest(name: String, title: String)(body: => Any)(using
      munit.Location
  ): Unit =
    recordedTestIn(recording)(name, title)(body)

  /** A test named `title` whose judgments are held to the rows of `name` in the recording `r`,
    * `name` a short tag of the test's own that its title's wording does not change; a tag
    * registered twice fails the suite's construction.
    */
  protected def recordedTestIn(r: Recording)(name: String, title: String)(body: => Any)(using
      munit.Location
  ): Unit =
    // a tag is one test's: two tests of one tag would read each other's judgments, so that one
    // that judges nothing could pass on the other's rows
    if registered.asScala.exists(_._1 == name) then
      fail(s"$name: a recorded test's tag registered twice")
    val _ = registered.add((name, r))
    val _ = titles.add(title)
    test(title) {
      current.withValue(Some(name)) {
        val _ = body
      }
      val mine = judgments.asScala.filter(_._1 == name).toVector
      // a recorded test that judges nothing holds nothing: it fails
      assert(mine.nonEmpty, s"$name: no case judged")
      val recorded = expectedOf(r).filter(_._1.startsWith(s"$name|"))
      assertEquals(mine.map(_._2).toSet, recorded.keySet, s"$name: the cases judged")
      assert(recorded.nonEmpty, s"$name: no recorded case")
    }

  /** The cells `cells` of the judgment of the case `key` in the running [[recordedTest]], the `n`
    * th of that key in it, held to the recording's.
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
    assertEquals(
      cells,
      expectedOf(recordingOf(name)).getOrElse(id, fail(s"$id: not recorded")),
      s"$id: the recorded judgment"
    )

/** A [[FlatRecorded]] suite of `fixtures/pre-conway-flat-rules`, the judgments of the flat
  * transaction rules (`rules.ShelleyLedger` and below), recorded once the era rules gave the same,
  * by the suites at the revision its README names; the flat side of those suites is gone, so the
  * recording cannot be made again.
  */
trait FlatRulesRecorded extends FlatRecorded:
  protected def recordingDir: Path = Path.of("fixtures/pre-conway-flat-rules")

/** The recordings of `fixtures/flat-tx-checks`: what the era predicates gave once the flat
  * transaction checks (`TxChecks`'s predicates of UTXOW and UTXO) gave the same, by the suites at
  * the revision its README names; the flat checks are gone, so the recordings cannot be made again.
  */
object FlatChecks:
  val dir: Path = Path.of("fixtures/flat-tx-checks")

  /** The recording `name` of the directory. */
  def apply(name: String): Recording = Recording(dir, name)

/** A [[FlatRecorded]] suite whose own recording is one of [[FlatChecks]]. */
trait FlatChecksRecorded extends FlatRecorded:
  protected def recordingDir: Path = FlatChecks.dir
  override protected def recording: Recording = FlatChecks(recordingName)
