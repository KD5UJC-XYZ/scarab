// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import munit.FunSuite
import scala.collection.immutable.SortedSet
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.RefScriptTotals.{
  verdict,
  BlockRead,
  Live,
  PlutusBytes,
  Totals,
  TxScripts,
  Verdict
}
import xyz.kd5ujc.scarab.ledger.era.conway.{ConwayImp, ConwayUTxO}
import xyz.kd5ujc.scarab.ledger.era.rules.ConwayBbody
import xyz.kd5ujc.scarab.ledger.era.{EraPParams, EraTx, EraTxBody}
import xyz.kd5ujc.scarab.ledger.state.Conway
import xyz.kd5ujc.scarab.plutus.PlutusLanguage
import xyz.kd5ujc.scarab.uplc.{Program, ProgramVersion}
import xyz.kd5ujc.scarab.uplc.cek.Terms.*
import xyz.kd5ujc.scarab.uplc.flat.FlatWriter

/** [[RefScriptTotals]] on blocks read from their bytes, against the ledger's own
  * `totalRefScriptSizeInBlock`: at version 10 its total is the one against the set before the
  * block; at 11 it adds each transaction's outputs for the next but removes none, which is the
  * total as applied where no transaction names an output one before it spent.
  */
class RefScriptTotalsSuite extends FunSuite:
  import ConwayImp.{B, Built, Out, Spec}

  private val address = ConwayImp.keyAddress(TestLedger.key())

  /** An output with a reference script of Plutus V3 of `size` bytes. */
  private def carrying(size: Int): Out =
    Out(address, 5000000, refScript = Some((3, B.bytes(Bytes(Vector.fill(size)(1.toByte))))))

  private val plain = Out(address, 5000000)

  private def in(n: Int): TxIn = TxIn(Bytes(Vector.fill(32)(n.toByte)), 0)

  private def tx(spec: Spec): Built = ConwayImp.encode(spec, Vector.empty)

  private def read(txs: Vector[Built]): Vector[TxScripts] = blockOf(txs).txs

  private def blockOf(txs: Vector[Built]): RefScriptTotals.BlockScripts =
    RefScriptTotals.read(ConwayImp.blockOf(10, txs)) match
      case Right(BlockRead(Some(_), Some(block))) => block
      case other                                  => fail(s"$other")

  private def reference(major: Int, set: Map[TxIn, Out], txs: Vector[Built]): Long =
    val t = EraTx.conway
    ConwayBbody.totalRefScriptSizeInBlock[Conway](
      EraPParams.conway.ppProtocolVersionL.get(ConwayImp.pp(major)),
      txs.map(_.era),
      ConwayUTxO.fromStored(ConwayImp.outputs(set.toVector*)).fold(e => fail(s"$e"), identity)
    )(using t, EraTxBody.conway, t.bodyOf.top, EraTxBody.conway.top)

  private val set = Map(in(1) -> carrying(100), in(2) -> carrying(30), in(3) -> plain)
  private val live: Live = Map(in(1) -> 100L, in(2) -> 30L)

  test("a script is counted once for each output named, whether spent, referenced or both") {
    val txs = Vector(
      tx(Spec(inputs = SortedSet(in(3)), refInputs = SortedSet(in(1), in(2)))),
      tx(Spec(inputs = SortedSet(in(2)), refInputs = SortedSet(in(1), in(2)))),
      tx(Spec(inputs = SortedSet(in(4)), collateral = SortedSet(in(1))))
    )
    val (after, totals) = RefScriptTotals(live, read(txs))
    assertEquals(totals, Totals(260, 260))
    assertEquals(totals.beforeBlock, reference(10, set, txs))
    assertEquals(totals.asApplied, reference(11, set, txs))
    assertEquals(after, Map(in(1) -> 100L))
  }

  test("the outputs of the block's own transactions count only as applied") {
    val made =
      tx(Spec(inputs = SortedSet(in(3)), outputs = Vector(carrying(7), carrying(7), plain)))
    val txs = Vector(
      made,
      tx(Spec(inputs = SortedSet(in(4)), refInputs = SortedSet(made.in(0), made.in(1), in(1)))),
      tx(Spec(inputs = SortedSet(made.in(0), made.in(2))))
    )
    val (after, totals) = RefScriptTotals(live, read(txs))
    assertEquals(totals, Totals(100, 121))
    assertEquals(totals.beforeBlock, reference(10, set, txs))
    assertEquals(totals.asApplied, reference(11, set, txs))
    assertEquals(after, live.updated(made.in(1), 7L))
  }

  test("a transaction flagged invalid spends its collateral and creates its collateral return") {
    val failed = tx(
      Spec(
        inputs = SortedSet(in(1)),
        outputs = Vector(carrying(9)),
        collateral = SortedSet(in(2)),
        collateralReturn = Some(carrying(11)),
        valid = false
      )
    )
    val txs = Vector(
      failed,
      tx(Spec(inputs = SortedSet(in(3)), refInputs = SortedSet(failed.in(0), failed.in(1), in(1))))
    )
    val (after, totals) = RefScriptTotals(live, read(txs))
    assertEquals(totals, Totals(200, 211))
    assertEquals(totals.beforeBlock, reference(10, set, txs))
    assertEquals(totals.asApplied, reference(11, set, txs))
    assertEquals(after, Map(in(1) -> 100L, failed.in(1) -> 11L))
  }

  test("a native reference script counts by its own bytes") {
    val timelock = B.arr(B.uint(4), B.uint(1000))
    val made = tx(
      Spec(
        inputs = SortedSet(in(3)),
        outputs = Vector(Out(address, 5000000, refScript = Some((0, timelock))))
      )
    )
    val txs =
      Vector(made, tx(Spec(inputs = SortedSet(in(4)), refInputs = SortedSet(made.in(0)))))
    val (_, totals) = RefScriptTotals(live, read(txs))
    assertEquals(totals, Totals(0, B.encode(timelock).size.toLong))
    assertEquals(totals.asApplied, reference(11, set, txs))
  }

  test("the Plutus scripts of every output are read, those that never enter the UTxO set too") {
    def spec(output: Int, back: Int, valid: Boolean) = tx(
      Spec(
        inputs = SortedSet(in(3)),
        outputs = Vector(carrying(output)),
        collateral = SortedSet(in(4)),
        collateralReturn = Some(carrying(back)),
        valid = valid
      )
    )
    assertEquals(
      blockOf(Vector(spec(7, 11, valid = true), spec(9, 8, valid = false))).plutus,
      Set(7, 11, 9, 8).map(n => PlutusBytes(PlutusLanguage.V3, Bytes(Vector.fill(n)(1.toByte))))
    )
  }

  test("a block finds the scripts of the blocks before it, and not those they spent") {
    val made = tx(Spec(inputs = SortedSet(in(1)), outputs = Vector(carrying(7))))
    val (after, _) = RefScriptTotals(live, read(Vector(made)))
    val next = Vector(tx(Spec(inputs = SortedSet(in(3)), refInputs = SortedSet(made.in(0), in(1)))))
    assertEquals(RefScriptTotals(after, read(next))._2, Totals(7, 7))
  }

  test("a script beyond a bound of the decoder is told from one within it, in every language") {
    def constrOf(fields: Int): Bytes = FlatWriter.script(
      Program(ProgramVersion.V1_1_0, lam(constr(0, Vector.fill(fields)(unit)*)))
    )
    // a constant of `levels` lists of integers, `(7 5)` each and `0`, with no value in it
    def constantOf(levels: Int): Bytes =
      import FlatWriter.{bits, cborBytes, natural, padded, tagList}
      val tags = Vector.fill(levels)(Vector(7, 5)).flatten :+ 0
      val program = natural(1) + natural(1) + natural(0) + bits(4, 4) + tagList(tags) + "0"
      Bytes.wrap(cborBytes(padded(program)))
    Vector(PlutusLanguage.V1, PlutusLanguage.V2, PlutusLanguage.V3).foreach { language =>
      def of(script: Bytes) = verdict(PlutusBytes(language, script))
      assertEquals(of(constrOf(1024)), Verdict.Reads)
      assertEquals(of(constrOf(1025)), Verdict.ManyFields)
      assertEquals(of(constantOf(15)), Verdict.Reads)
      assertEquals(of(constantOf(16)), Verdict.ManyTags)
      assertEquals(of(Bytes(Vector(1.toByte))), Verdict.Refused)
    }
  }
