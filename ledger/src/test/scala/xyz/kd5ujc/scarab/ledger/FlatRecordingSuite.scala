// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import cats.data.{Chain, NonEmptyChain}
import scala.collection.immutable.{SortedMap, TreeMap}
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.era.Mismatch as EraMismatch
import xyz.kd5ujc.scarab.ledger.era.rules.{ShelleyUtxoEvent, ShelleyUtxoPredFailure}
import xyz.kd5ujc.scarab.ledger.state.{Coin, Shelley}
import xyz.kd5ujc.scarab.protocol.StateLayout

/** A cell of the recordings of deleted code's judgments ([[FlatRecording.cell]]) tells apart the
  * values the comparisons it replaces told apart: a failure's field, one failure among several and
  * their order, an event, a counter, a field of the node's UTxO set, a value inside a `Chain`; it
  * gives equal values one cell however their maps and sets were built; and it refuses a value whose
  * text is no content (`Object.toString`).
  */
class FlatRecordingSuite extends munit.FunSuite:
  private def differ(what: String)(a: Any, b: Any): Unit =
    assertNotEquals(a, b, s"$what: the values are equal")
    assertNotEquals(FlatRecording.cell(a), FlatRecording.cell(b), what)

  private def fee(n: Long): ShelleyUtxoPredFailure[Shelley] =
    ShelleyUtxoPredFailure.FeeTooSmallUTxO[Shelley](EraMismatch(Coin(n), Coin(100)))
  private val empty: ShelleyUtxoPredFailure[Shelley] =
    ShelleyUtxoPredFailure.InputSetEmptyUTxO[Shelley]()

  test("a failure's field, one failure more, and the failures' order") {
    differ("field")(List(fee(1)), List(fee(2)))
    differ("one more")(List(fee(1)), List(fee(1), empty))
    differ("order")(List(fee(1), empty), List(empty, fee(1)))
  }

  test("a failure inside a non-empty chain, as the rules give their failures") {
    differ("chain")(NonEmptyChain(fee(1), empty).toChain, NonEmptyChain(fee(2), empty).toChain)
    differ("chain itself")(Chain(fee(1)), Chain(fee(2)))
  }

  test("an event and a counter") {
    val id = Bytes(Vector.fill(32)(7.toByte))
    differ("event")(
      List(ShelleyUtxoEvent.TotalDeposits[Shelley](id, Coin(1))),
      List(ShelleyUtxoEvent.TotalDeposits[Shelley](id, Coin(2)))
    )
    differ("counters")((1L, 0L, 1L), (1L, 0L, 2L))
  }

  test("a field of the node's UTxO set: a change's stamp, the count, the flushed stamp") {
    val in = TxIn(Bytes(Vector.fill(32)(1.toByte)), 0)
    val out = TestLedger.out(TestLedger.key(0x11.toByte).address(), 5000000)
    val u = Utxo.fromMap(Map(in -> out))
    differ("stamp")(u.at(1).updated(in, out), u.at(2).updated(in, out))
    differ("count")(u, u.copy(count = u.count + 1))
    differ("flushed")(u, u.copy(flushed = u.flushed + 1))
  }

  test(
    "the rule and block recordings keep the pre-W49 fields and distinguish populated additions"
  ) {
    val emptyPool = state.Empty.pState
    assertEquals(FlatRecording.canonical(emptyPool), "P6:PState4(M0{}M0{}M0{}M0{})")
    assertEquals(FlatRecording.canonicalOfBlocks(emptyPool), "PState({},{},{},{})")
    val bytes = Bytes(Vector.fill(32)(7.toByte))
    val key = state.BlsVerKeyHash.fromBytes(bytes).fold(e => fail(e.toString), identity)
    val withKey = emptyPool.copy(blsKeyHashes = emptyPool.blsKeyHashes + key)
    val ledger = state.Empty.ledgerState[Shelley](TestLedger.params(2))
    val oldFields = FlatRecording.canonical(ledger.cert) + FlatRecording.canonical(ledger.utxo)
    assertEquals(FlatRecording.canonical(ledger), s"P11:LedgerState2($oldFields)")
    assertEquals(
      FlatRecording.canonicalOfBlocks(ledger),
      s"LedgerState(${FlatRecording.canonicalOfBlocks(ledger.cert)},${FlatRecording.canonicalOfBlocks(ledger.utxo)})"
    )
    val header = state.Hash32.fromBytes(bytes).fold(e => fail(e.toString), identity)
    val announcement = state.EbAnnouncement(
      EbAnnouncement(xyz.kd5ujc.scarab.protocol.EbHash.fromBytes(bytes), 42L),
      state.SlotNo.fromUnsigned(1),
      header,
      isApplied = false
    )
    val withAnnouncement = ledger.copy[Shelley](lastEbAnnouncement = Some(announcement))
    for render <- List(FlatRecording.canonical, FlatRecording.canonicalOfBlocks) do
      assertNotEquals(render(withKey), render(emptyPool))
      assertNotEquals(render(withAnnouncement), render(ledger))
      assertNotEquals(
        render(withAnnouncement),
        render(ledger.copy[Shelley](lastEbAnnouncement = Some(announcement.copy(isApplied = true))))
      )
  }

  test("equal maps and sets built in another order have one cell") {
    val a = Map(1 -> "a", 2 -> "b", 3 -> "c", 4 -> "d", 5 -> "e")
    val b = Map(5 -> "e", 4 -> "d", 3 -> "c", 2 -> "b", 1 -> "a")
    assertEquals(FlatRecording.cell(a), FlatRecording.cell(b))
    assertEquals(FlatRecording.cell(Set(3, 1, 2)), FlatRecording.cell(Set(2, 3, 1)))
    assertEquals(
      FlatRecording.cell(TreeMap(1 -> "a", 2 -> "b")),
      FlatRecording.cell(SortedMap(2 -> "b", 1 -> "a"))
    )
  }

  test(
    "a collection's elements are delimited: no element and an empty one, one with a comma and two"
  ) {
    differ("empty")(Vector.empty[String], Vector(""))
    differ("comma")(Vector("a,b"), Vector("a", "b"))
    differ("nested")(
      Vector(Vector("a"), Vector.empty[String]),
      Vector(Vector.empty[String], Vector("a"))
    )
  }

  test("a script's argument: two 33-byte byte strings differing in their last byte") {
    val a = Bytes(Vector.fill(33)(1.toByte))
    val b = Bytes(Vector.fill(32)(1.toByte) :+ 2.toByte)
    differ("bytes")(
      xyz.kd5ujc.scarab.uplc.PlutusData.B(a),
      xyz.kd5ujc.scarab.uplc.PlutusData.B(b)
    )
  }

  test("a stored proposal's bytes: a ratio written 2/4 and written 1/2") {
    // `#6.30([2, 4])` and `#6.30([1, 2])`: one value decoded, two proposals stored
    def proposal(hex: String) =
      ParamUpdate(Map(10 -> Bytes.fromHex(hex).fold(e => fail(e.message), identity)))
    differ("proposal")(proposal("d81e820204"), proposal("d81e820102"))
  }

  test("a value whose text is Object.toString's fails the recording") {
    final class Opaque
    intercept[munit.FailException](FlatRecording.cell(List(new Opaque)))
  }

  /** A recorded suite of the tags `tags`, whose recording is never read. */
  private final class Tagged(tags: String*) extends FlatRecorded:
    protected def recordingDir: java.nio.file.Path = java.nio.file.Path.of("fixtures")
    protected def recordingName: String = "no-recording.jsonl"
    tags.foreach(t => recordedTest(t, s"test $t")(()))

  test("a recorded test's tag registered twice fails the suite at registration") {
    val _ = Tagged("a", "b")
    intercept[munit.FailException](Tagged("a", "b", "a"))
  }

  // every leaf class the cells take as text has a pair of values unequal in one field its equality
  // compares, whose cells differ; a class not in the list is refused (the cases above and below)
  test("each leaf class known to be whole tells apart values unequal in one compared field") {
    val witnesses: Map[Class[?], (Any, Any)] = Map(
      classOf[Bytes] -> (Bytes(Vector(1, 2).map(_.toByte)), Bytes(Vector(1, 3).map(_.toByte))),
      classOf[xyz.kd5ujc.scarab.codec.Rational] ->
        (xyz.kd5ujc.scarab.codec.Rational(1, 3), xyz.kd5ujc.scarab.codec.Rational(1, 4))
    )
    assertEquals(witnesses.keySet, FlatRecording.faithfulLeaves)
    witnesses.foreach((c, pair) => differ(c.getName)(pair._1, pair._2))
    // a NonEmptyVector, by its elements, each delimited
    differ("NonEmptyVector")(
      cats.data.NonEmptyVector.of(fee(1), empty),
      cats.data.NonEmptyVector.of(fee(2), empty)
    )
    differ("NonEmptyVector of texts")(
      cats.data.NonEmptyVector.of("a, b", "c"),
      cats.data.NonEmptyVector.of("a", "b, c")
    )
    // an element's fields delimited, not its text
    differ("NonEmptyVector of a case class's texts")(
      cats.data.NonEmptyVector.one(FlatRecordingSuite.Pair("a,b", "c")),
      cats.data.NonEmptyVector.one(FlatRecordingSuite.Pair("a", "b,c"))
    )
    differ("NonEmptyVector of a case class whose text is its own")(
      cats.data.NonEmptyVector.one(FlatRecordingSuite.Terse(1, 2)),
      cats.data.NonEmptyVector.one(FlatRecordingSuite.Terse(1, 3))
    )
  }

  test("a leaf of a class not known to be whole fails the recording") {
    // equal by its fields, which its text leaves out (`FlatRecordingSuite.Partial`)
    intercept[munit.FailException](FlatRecording.cell(List(FlatRecordingSuite.Partial(1, 2))))
    // also inside a NonEmptyVector, alone or in a case class's field
    intercept[munit.FailException](
      FlatRecording.cell(cats.data.NonEmptyVector.one(FlatRecordingSuite.Partial(1, 2)))
    )
    intercept[munit.FailException](
      FlatRecording.cell(cats.data.NonEmptyVector.one(Some(FlatRecordingSuite.Partial(1, 2))))
    )
  }

  test("a past horizon's era summaries keep their cell, which no text leaf shares") {
    val summaries = cats.data.NonEmptyVector.one(
      Horizon.Era(Horizon.Edge(0, 0, 0), None, Horizon.Params(1, 1, 1, 1))
    )
    // the text the recordings of the Babbage forecast horizons were made with
    val recorded = "NonEmptyVector(Era(Edge(0,0,0),None,Params(1,1,1,1)))"
    assertEquals(FlatRecording.canonical(summaries), s"${recorded.length}:$recorded")
    // the same text as a text leaf is refused, rather than given the vector's cell
    intercept[munit.FailException](FlatRecording.cell(recorded))
  }

  test(
    "an era summary's Peras rounds are left out of the cell where there are none, and only there"
  ) {
    def cell(start: BigInt, end: BigInt, length: Option[BigInt]) = FlatRecording.cell(
      cats.data.NonEmptyVector.one(
        Horizon.Era(
          Horizon.Edge(0, 0, 0, start),
          Some(Horizon.Edge(1, 1, 1, end)),
          Horizon.Params(1, 1, 1, 1, length)
        )
      )
    )
    val cells = Vector(
      cell(0, 0, None),
      cell(1, 0, None),
      cell(0, 1, None),
      cell(0, 0, Some(0)),
      cell(0, 0, Some(1))
    )
    assertEquals(cells.distinct, cells)
  }

  test("a past horizon of the 11.1 layout has the cell it was recorded with, any other its own") {
    val eras = cats.data.NonEmptyVector.one(
      Horizon.Era(Horizon.Edge(0, 0, 0), None, Horizon.Params(1, 1, 1, 1))
    )
    assertEquals(
      FlatRecording.canonical(Horizon(StateLayout.Node11_1, eras)),
      s"P7:Horizon1(${FlatRecording.canonical(eras)})"
    )
    assertNotEquals(
      FlatRecording.cell(Horizon(StateLayout.Node11_2, eras)),
      FlatRecording.cell(Horizon(StateLayout.Node11_1, eras))
    )
  }

  test("a script failure's cause is content-free by design, its term left out of the cell") {
    val a = xyz.kd5ujc.scarab.uplc.cek.Cause(xyz.kd5ujc.scarab.uplc.Term.error)
    val b = xyz.kd5ujc.scarab.uplc.cek.Cause(xyz.kd5ujc.scarab.uplc.Term.error)
    assertEquals(FlatRecording.contentFreeLeaves, Set[Class[?]](a.getClass))
    assertEquals(FlatRecording.cell(a), FlatRecording.cell(b))
  }

object FlatRecordingSuite:
  /** A case class of two texts, whose own text does not delimit them. */
  final case class Pair(a: String, b: String)

  /** A class equal by two fields whose text shows one. */
  final class Partial(val shown: Int, val hidden: Int):
    override def equals(that: Any): Boolean = that match
      case o: Partial => shown == o.shown && hidden == o.hidden
      case _          => false
    override def hashCode: Int = (shown, hidden).##
    override def toString: String = s"Partial($shown)"

  /** A case class whose text leaves out its second field. */
  final case class Terse(shown: Int, hidden: Int):
    override def toString: String = s"Terse($shown)"
