// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.forge

import io.circe.parser.parse
import java.nio.file.{Files, Path}
import scala.jdk.CollectionConverters.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.{TestLedger, TxIn}
import xyz.kd5ujc.scarab.ledger.era.rules.LedgerMempoolEra
import xyz.kd5ujc.scarab.ledger.rules.NativeRules
import xyz.kd5ujc.scarab.ledger.state.{Alonzo, Babbage}
import xyz.kd5ujc.scarab.node.mempool.*
import xyz.kd5ujc.scarab.protocol.{Era, ReferenceBuild}

class PreparedPaymentRematchSuite extends munit.FunSuite:
  test(
    "both ledger eras produce the recorded signed payment's output on a reverse rematch, and its Babbage row is carried only into Babbage"
  ) {
    val reference = Path.of("scripts/oracle/prepared-table-diffs")
    val payment = Bytes
      .fromHex(Files.readAllLines(reference.resolve("transactions.hex")).asScala(1))
      .toOption
      .get
    val native = parse(Files.readString(reference.resolve("result.json"))).toOption.get.hcursor
    val outputs = native.get[Vector[String]]("paymentOutputs").toOption.get
    val funds = Vector(
      TxIn(Bytes(Vector.fill(32)(11.toByte)), 0) -> TestLedger.out(
        TestLedger.key(0x3b.toByte).address(),
        10 * TxKit.ada
      )
    )
    val older = EarlierPools.ledger(LedgerMempoolEra.SAlonzo, NativeRules.stateIn[Alonzo](6, funds))
    val newer =
      EarlierPools.ledger(LedgerMempoolEra.SBabbage, NativeRules.stateIn[Babbage](8, funds))
    val env =
      TxKit.env.copy(
        globals = TxKit.env.globals.copy(referenceBuild = ReferenceBuild.Leios),
        leiosPreparation = LeiosPreparation.W49
      )
    val (pool, entry) = MempoolState
      .empty(Right(newer), 1000, None)
      .add(payment, env, Source.Local)
      .fold(r => fail(r.message), identity)
    val (rematched, dropped) = pool.snapshotAt(older, 1002, env)
    val applied = rematched.current.toOption.get.utxo
    val (same, _) = pool.snapshotAt(newer, 1002, env)
    val key = TxIn(entry.id, 0)
    assertEquals(dropped, Vector.empty)
    assertEquals(rematched.entries.map(_.id), Vector(entry.id))
    assertEquals(
      entry.held.tableDiff.values.count(_.isDefined),
      native.get[Int]("paymentInsertedRows").toOption.get
    )
    assertEquals(applied.get(key).map(_.raw.hex).toVector, outputs)
    assertEquals(entry.held.tableDiff.get(key).flatten.map(_.raw.hex).toVector, outputs)
    assert(native.get[Boolean]("paymentRowBytesEqual").toOption.get)
    assertEquals(
      EarlierSnapshots.carryTables(older.utxo, applied, rematched.entries, Era.Alonzo),
      Left(EarlierSnapshots.Anachrony(Mempool.Ticket.of(entry)))
    )
    assertEquals(
      EarlierSnapshots
        .carryTables(newer.utxo, same.current.toOption.get.utxo, same.entries, Era.Babbage)
        .map(_.get(key).map(_.raw.hex).toVector),
      Right(outputs)
    )
  }
