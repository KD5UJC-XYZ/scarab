// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import scala.jdk.CollectionConverters.*
import munit.Assertions
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.{PlutusStats, Utxo}
import xyz.kd5ujc.scarab.ledger.state.{
  BlocksMade,
  EraTag,
  LedgerState,
  ProtVer,
  ShelleyBasedEra,
  Word64
}
import xyz.kd5ujc.scarab.node.ntc.{FlatRecordings, ReferenceRefusalSuite}
import xyz.kd5ujc.scarab.protocol.ReferenceBuild
import xyz.kd5ujc.scarab.storage.haskell.state.UtxoCodecs

/** The judgments the flat block path (`EraBlock.body`, the flat `ShelleyBbody`) gave on the blocks
  * of `PreAlonzoBbodySuite` and `PreConwayBbodySuite`, recorded before it was deleted, for the
  * suites that hold the era runs of Shelley to Babbage to them (`fixtures/pre-conway-flat-blocks`,
  * #85). The recording was made by these suites, each judgment recorded once the flat side gave the
  * same as the era side; the flat side is gone, so it cannot be made again.
  */
object FlatBlockRecordings:
  private val Dir = Path.of("fixtures/pre-conway-flat-blocks")

  /** The digest of a ledger state as the recordings hold it: the Haskell state's encoding of `ls`
    * in the 11.1 layout at protocol version 9 (which writes the UTxO set as an empty map), then the
    * node's UTxO set whole ([[utxoText]]), then the state's canonical text ([[canonical]]: every
    * field the state's equality compares, the pools' BLS keys, which the 11.1 encoding drops, and
    * the stored parameters whole, the fields out of the era among them, which the era's encoding
    * omits), the first 16 hex digits of the SHA-256 of the three.
    */
  def state[E <: EraTag](ls: LedgerState[E])(using sbe: ShelleyBasedEra[E]): String =
    given ProtVer = ProtVer(Word64.fromUnsigned(9), Word64.zero)
    val codecs = ReferenceRefusalSuite
      .stateCodecs(ReferenceBuild.Release11_1)
      .fold(e => Assertions.fail(e.message), identity)
    FlatRecordings.digest(
      codecs.ledgerState[E].encodeUnchecked(ls) ++
        Bytes.fromArray(utxoText(ls.utxo.utxo.utxo).getBytes(StandardCharsets.UTF_8)) ++
        Bytes.fromArray(canonical(ls).getBytes(StandardCharsets.UTF_8))
    )

  /** `a` as text that two equal values share however their maps and sets were built: a case class
    * by its name and its fields, a map's entries and a set's elements sorted by their text (as the
    * persisted encoders sort them), a sequence in its order, anything else by its `toString`.
    * Recursive over the value's nesting, which the recorded states keep shallow.
    */
  def canonical(a: Any): String = a match
    case m: scala.collection.Map[?, ?] =>
      m.iterator
        .map((k, v) => s"${canonical(k)}->${canonical(v)}")
        .toVector
        .sorted
        .mkString("{", ",", "}")
    case xs: scala.collection.Set[?] =>
      xs.iterator.map(canonical).toVector.sorted.mkString("#{", ",", "}")
    case xs: Iterable[?] => xs.iterator.map(canonical).mkString("[", ",", "]")
    // the fields rc-2026w49 added (feat/1573-w49), which the recordings predate, render as before
    // them while they hold nothing, as in every era the recordings hold: the ledger state's last
    // endorser-block announcement and the pools' BLS key hashes
    case p: Product if p.productArity > 0 =>
      p.productElementNames
        .zip(p.productIterator)
        .filterNot((name, value) => addedAtW49(name) && isEmpty(value))
        .map((_, value) => canonical(value))
        .mkString(s"${p.productPrefix}(", ",", ")")
    case other => other.toString

  private val addedAtW49: Set[String] = Set("lastEbAnnouncement", "blsKeyHashes")

  private def isEmpty(value: Any): Boolean = value match
    case o: Option[?]                     => o.isEmpty
    case xs: scala.collection.Iterable[?] => xs.isEmpty
    case _                                => false

  /** The node's UTxO set (`Utxo`) as text, every field its equality compares: each change of the
    * diff with its stamp, each resident entry, the stake and pointer stake, the coin, count, stamp
    * and flushed stamp; inputs in the Haskell state's encoding, outputs in it and as the bytes they
    * were read from, with their value's size, reference script and address as read, every
    * collection sorted.
    */
  private def utxoText(u: Utxo): String =
    def in(i: xyz.kd5ujc.scarab.ledger.TxIn): String = UtxoCodecs.txIn.encodeUnchecked(i).hex
    // the output as the reference writes it, then the bytes it was read from, its value's size, the
    // reference script it holds (which the encoding reads again from the bytes) and its address as
    // read (its kind and credentials, which the encoding writes as the address's bytes alone)
    def out(o: xyz.kd5ujc.scarab.ledger.TxOut): String =
      s"${UtxoCodecs.txOut.encodeUnchecked(o).hex}/${o.raw.hex}/${o.valueSize}/" +
        s"${canonical(o.scriptRef)}/${canonical(o.address)}"
    val diff = u.diff.toVector
      .map((i, c) => s"${in(i)} ${c.stamp} ${c.out.fold("-")(out)}")
      .sorted
    val resident = u.resident.toVector.map((i, o) => s"${in(i)} ${out(o)}").sorted
    val stake = u.stake.toVector.map((c, v) => s"$c $v").sorted
    val ptr = u.ptrStake.toVector.map((p, v) => s"$p $v").sorted
    (Vector(s"coin ${u.coin} count ${u.count} stamp ${u.stamp} flushed ${u.flushed}") ++
      diff.map("d " + _) ++ resident.map("r " + _) ++ stake.map("s " + _) ++ ptr.map("p " + _))
      .mkString("\n")

  /** The blocks made, each pool's key hash and count, in the map's order. */
  def made(m: BlocksMade): String =
    FlatRecordings.digest(
      Bytes.fromArray(
        BlocksMade.iso
          .get(m)
          .iterator
          .map((k, n) => s"$k $n")
          .mkString("\n")
          .getBytes(StandardCharsets.UTF_8)
      )
    )

  /** The phase-2 counters, field by field. */
  def plutus(p: PlutusStats): String =
    s"${p.succeeded}/${p.failed}/${p.scripts}/${p.integrityChecked}"

  private def lines(name: String): Vector[io.circe.Json] =
    Files
      .readAllLines(Dir.resolve(name))
      .asScala
      .toVector
      .filter(_.nonEmpty)
      .map(l => io.circe.parser.parse(l).fold(e => Assertions.fail(s"$name: $e"), identity))

  private def field(name: String, j: io.circe.Json, key: String): String =
    j.hcursor.get[String](key).fold(e => Assertions.fail(s"$name: $key, $e"), identity)

  /** The rows of the recording `name`: each case's cells, failing the test where a case occurs
    * twice.
    */
  def recorded(name: String): Map[String, Vector[String]] =
    val rows = lines(name).map(j => field(name, j, "case") -> field(name, j, "r"))
    val ids = rows.map(_._1)
    val twice = ids.diff(ids.distinct).distinct
    if twice.nonEmpty then Assertions.fail(s"$name: a case more than once: $twice")
    rows.toMap.map((k, v) => k -> v.split(' ').toVector)

/** A suite whose block judgments are held to a recording of the flat block path's
  * ([[FlatBlockRecordings]]): each test that judges blocks is a [[recordedTest]], which takes the
  * cells of every judgment it makes ([[recordedAs]]), in order, and holds them, and the cases it
  * judged, to the recording's rows of that test, every row of the test judged once more.
  */
trait FlatBlockRecorded extends munit.FunSuite:
  /** The recording's file name in `fixtures/pre-conway-flat-blocks`. */
  protected def recordingName: String

  private lazy val expected: Map[String, Vector[String]] =
    FlatBlockRecordings.recorded(recordingName)

  private val current = scala.util.DynamicVariable[Option[String]](None)
  private val registered = java.util.concurrent.ConcurrentLinkedQueue[String]()

  // every test of the recording is one of the suite's: a recorded test removed leaves its rows
  // unchecked, which this refuses
  test("every test the recording holds is one of the suite's") {
    val tags = expected.keySet.map(_.takeWhile(_ != '|'))
    assertEquals(tags -- registered.asScala.toSet, Set.empty[String], "recorded tests no test runs")
    assert(tags.nonEmpty, "an empty recording")
  }
  private val judgments =
    java.util.concurrent.ConcurrentLinkedQueue[(String, String, Vector[String])]()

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
      val recorded = expected.filter(_._1.startsWith(s"$name|"))
      assertEquals(mine.map(_._2).toSet, recorded.keySet, s"$name: the cases judged")
      assert(recorded.nonEmpty, s"$name: no recorded case")
    }

  /** The cells `cells` of the judgment of the case `key` in the running [[recordedTest]], the `n`
    * th of that key in it: held to the recording's, or kept for it when recording.
    */
  protected def recordedAs(key: String, cells: Vector[String]): Unit =
    val name = current.value.getOrElse(fail(s"$key: judged outside a recorded test"))
    val sameKey = judgments.asScala.count(j => j._1 == name && j._2.startsWith(s"$name|$key#"))
    val id = s"$name|$key#$sameKey"
    val _ = judgments.add((name, id, cells))
    assertEquals(
      cells,
      expected.getOrElse(id, fail(s"$id: not recorded")),
      s"$id: the flat block path's recorded judgment"
    )
