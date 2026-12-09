// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.forge

import io.circe.parser.parse
import java.nio.file.{Files, Path}
import scala.jdk.CollectionConverters.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.{Block, TestLedger, TxIn}
import xyz.kd5ujc.scarab.ledger.era.rules.LedgerMempoolEra
import xyz.kd5ujc.scarab.ledger.rules.NativeRules
import xyz.kd5ujc.scarab.ledger.state.{Alonzo, Babbage}
import xyz.kd5ujc.scarab.node.mempool.*
import xyz.kd5ujc.scarab.protocol.{Era, ReferenceBuild, StateLayout}

class PreparedAdmissionOriginSuite extends munit.FunSuite:
  private val normal = TxIn(Bytes(Vector.fill(32)(11.toByte)), 0)
  private val funded = TestLedger.out(TestLedger.key(0x3b.toByte).address(), 10 * TxKit.ada)
  private val funds = Vector(normal -> funded)

  test("a second rematch still classifies an inserted payment row by its original admission era") {
    val cases = Path.of("scripts/oracle/prepared-table-diffs/transactions.hex")
    val payment = Bytes.fromHex(Files.readAllLines(cases).asScala(1)).toOption.get
    val alonzo =
      EarlierPools.ledger(LedgerMempoolEra.SAlonzo, NativeRules.stateIn[Alonzo](6, funds))
    val babbage =
      EarlierPools.ledger(LedgerMempoolEra.SBabbage, NativeRules.stateIn[Babbage](8, funds))
    val env = TxKit.env.copy(
      globals = TxKit.env.globals.copy(referenceBuild = ReferenceBuild.Leios),
      leiosPreparation = LeiosPreparation.W49
    )
    val (pool, admission) = MempoolState
      .empty(Right(babbage), 1000, None)
      .add(payment, env, Source.Local)
      .fold(r => fail(r.message), identity)
    val (first, dropped) = pool.snapshotAt(alonzo, 1002, env)
    val (second, droppedAgain) = first.snapshotAt(babbage, 1003, env)
    assertEquals(dropped, Vector.empty)
    assertEquals(droppedAgain, Vector.empty)
    assertEquals(first.entries.map(_.era), Vector(Era.Alonzo))
    assertEquals(second.entries.map(_.era), Vector(Era.Babbage))
    val oracle = Path.of("scripts/oracle/prepared-table-diffs")
    val native = parse(Files.readString(oracle.resolve("direction.json"))).toOption.get.hcursor
    val nativeLedger = parse(Files.readString(oracle.resolve("result.json"))).toOption.get.hcursor
    val output = nativeLedger.get[Vector[String]]("paymentOutputs").toOption.get
    val rows = admission.held.tableDiff
    assertEquals(rows.valuesIterator.flatten.map(_.raw.hex).toVector, output)
    List(
      ("same", Era.Babbage, Era.Babbage, true),
      ("forward", Era.Alonzo, Era.Babbage, true),
      ("reverse", Era.Babbage, Era.Alonzo, false)
    ).foreach { case (name, from, to, defined) =>
      val result = native.get[io.circe.Json](name).toOption.get
      assertEquals(result.isNull, !defined)
      assertEquals(result.asString.toVector, if defined then output else Vector.empty)
      assertEquals(Held.AdmissionTables(from, rows).canProjectTo(to), result.asString.nonEmpty)
    }
    Vector(admission, first.entries.head, second.entries.head).foreach { entry =>
      assertEquals(entry.held.tableDiff, admission.held.tableDiff)
      assert(!entry.held.canProjectTablesTo(Era.Alonzo))
      assert(entry.held.canProjectTablesTo(Era.Babbage))
      assert(entry.held.canProjectTablesTo(Era.Conway))
    }
  }

  test("a deletion has no era-indexed output to project") {
    val deletes = Held.AdmissionTables(Era.Babbage, Map(normal -> None))
    assert(deletes.canProjectTo(Era.Alonzo))
    assert(deletes.canProjectTo(Era.Babbage))
    assert(deletes.canProjectTo(Era.Conway))
  }

  List("slot1156258-842a18e8", "slot1613451-f42cda3f").foreach { name =>
    test(s"the Babbage-only fields of the captured payment $name fail Alonzo decoding") {
      val capture =
        parse(Files.readString(Path.of(s"fixtures/preview/plutus/$name.json"))).toOption.get.hcursor
      def field(key: String) = Bytes.fromHex(capture.get[String](key).toOption.get).toOption.get
      val auxiliary = capture
        .get[Option[String]]("auxiliary")
        .toOption
        .get
        .map(s => Bytes.fromHex(s).toOption.get)
      val parts = Block.Transaction(
        field("body"),
        field("witnesses"),
        auxiliary,
        capture.get[Boolean]("isValid").toOption.get
      )
      assert(EarlierRead.of(LedgerMempoolEra.SBabbage, parts, StateLayout.Leios).isRight)
      assert(EarlierRead.of(LedgerMempoolEra.SAlonzo, parts, StateLayout.Leios).isLeft)
    }
  }
