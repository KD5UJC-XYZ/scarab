// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.rules

import munit.FunSuite
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.ledger.{Address, TestLedger, TxIn, TxOut}
import xyz.kd5ujc.scarab.ledger.era.conway.ConwayTestKit
import xyz.kd5ujc.scarab.ledger.era.rules.ConwayPhase2

class TxDependenciesSuite extends FunSuite:
  private val dummyAddr: Address =
    Address.decode(Bytes.fromHex("61" + "11" * 28).toOption.get).toOption.get

  private def txFootprint(
      n: Int,
      inputs: Vector[TxIn] = Vector.empty,
      refs: Vector[TxIn] = Vector.empty,
      collateral: Vector[TxIn] = Vector.empty,
      collateralReturn: Option[TxOut] = None,
      valid: Boolean = true
  ): (Bytes, TxDependencies.Footprint) =
    val defaultIn = Vector(TestLedger.txIn(100000 + n))
    val built = ConwayTestKit.tx(
      ConwayTestKit.Body(
        inputs = if inputs.nonEmpty then inputs else defaultIn,
        outputs = Vector(ConwayTestKit.out(dummyAddr, 1000000L + n)),
        fee = BigInt(200000L),
        collateral = collateral,
        collateralReturn = collateralReturn,
        referenceInputs = refs
      ),
      Vector.empty,
      isValid = valid
    )
    built.id -> ConwayPhase2.footprint(built.typed)

  private def created(id: Bytes) = TxIn(id, 0)

  test("independent spends and shared reference reads share a batch") {
    val ref = TestLedger.txIn(99)
    val txs =
      Vector.tabulate(4)(i => txFootprint(i, Vector(TestLedger.txIn(i)), Vector(ref))._2)
    assertEquals(TxDependencies.levelsOf(txs, txs.indices.toSet), Vector(1, 1, 1, 1))
  }

  test("ordinary transactions transmit script dependencies transitively") {
    val (idA, a) = txFootprint(0)
    val (idB, b) = txFootprint(1, Vector(created(idA)))
    val (_, c) = txFootprint(2, Vector(created(idB)))
    val (_, d) = txFootprint(3)
    assertEquals(
      TxDependencies.levelsOf(Vector(a, b, c, d), Set(0, 2, 3)),
      Vector(1, 1, 2, 1)
    )
  }

  test("a reference reader precedes a later consumer, but never waits for later readers") {
    val ref = TestLedger.txIn(99)
    val (_, a) = txFootprint(0, refs = Vector(ref))
    val (_, b) = txFootprint(1, refs = Vector(ref))
    val (_, c) = txFootprint(2, Vector(ref))
    assertEquals(TxDependencies.levelsOf(Vector(a, b, c), Set(0, 1, 2)), Vector(1, 1, 2))
  }

  test("invalid transactions create only their collateral return and consume collateral") {
    val col = Vector(TestLedger.txIn(1))
    val (idA, a) = txFootprint(
      0,
      Vector(TestLedger.txIn(0)),
      collateral = col,
      collateralReturn = Some(ConwayTestKit.out(dummyAddr, 500000L)),
      valid = false
    )
    val returns = TxIn(idA, 1)
    assertEquals(a.creates, Vector(returns))
    assertEquals(a.consumes, col.toSet)
    val (_, b) = txFootprint(1, Vector(returns))
    val (_, c) = txFootprint(2, Vector(created(idA)))
    val (_, d) = txFootprint(3, refs = col)
    assertEquals(
      TxDependencies.levelsOf(Vector(a, b, c, d), Set(0, 1, 2, 3)),
      Vector(1, 2, 1, 2)
    )
  }

  test(
    "an invalid transaction reading an earlier block output via ordinary or reference input waits for it"
  ) {
    val (idProducer, producer) = txFootprint(10)
    val produced = created(idProducer)
    val (_, invalidOrdinary) = txFootprint(
      11,
      inputs = Vector(produced),
      collateral = Vector(TestLedger.txIn(50)),
      collateralReturn = Some(ConwayTestKit.out(dummyAddr, 500000L)),
      valid = false
    )
    val (_, invalidReference) = txFootprint(
      12,
      inputs = Vector(TestLedger.txIn(51)),
      refs = Vector(produced),
      collateral = Vector(TestLedger.txIn(52)),
      collateralReturn = Some(ConwayTestKit.out(dummyAddr, 500000L)),
      valid = false
    )
    assert(invalidOrdinary.reads.contains(produced))
    assert(!invalidOrdinary.consumes.contains(produced))
    assert(invalidReference.reads.contains(produced))
    assertEquals(
      TxDependencies.levelsOf(
        Vector(producer, invalidOrdinary, invalidReference),
        Set(0, 1, 2)
      ),
      Vector(1, 2, 2)
    )
  }

  test("a chain of 20,000 outside-supplied transactions is stack safe") {
    val chain = (0 until 20000).foldLeft(Vector.empty[(Bytes, TxDependencies.Footprint)]) {
      (xs, i) =>
        val id = Blake2b.hash256.hash(Bytes.fromArray(s"dep-$i".getBytes("UTF-8")))
        val ins = xs.lastOption.toVector.map(p => created(p._1))
        xs :+ (id -> TxDependencies.Footprint(ins.toSet, ins.toSet, Vector(created(id))))
    }
    val footprints = chain.map(_._2)
    val result = new java.util.concurrent.atomic.AtomicReference[Either[Throwable, Vector[Int]]]()
    val thread = new Thread(
      null,
      () =>
        result.set(
          try Right(TxDependencies.levelsOf(footprints, footprints.indices.toSet))
          catch case scala.util.control.NonFatal(e) => Left(e)
        ),
      "dependency-small-stack",
      256 * 1024
    )
    thread.start()
    thread.join()
    assertEquals(result.get().fold(throw _, identity).lastOption, Some(20000))
  }
