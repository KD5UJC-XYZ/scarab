// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.rules

import munit.FunSuite
import scala.util.Random
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.{TestLedger, TxIn, TxOut as FlatTxOut, Value as FlatValue}
import xyz.kd5ujc.scarab.ledger.era.{StoredTxOut, TxOut, UTxO}
import xyz.kd5ujc.scarab.ledger.state.Shelley

/** A run's one-pass read of the stored outputs ([[ShelleyUtxo.readKnown]], #85) against the read it
  * stands for: those the run read before for the very output the set holds given as read, the
  * others read as [[ShelleyUtxo.readStored]] reads them, and the first input in input order whose
  * output the era does not read the defect, whatever the order the outputs come in.
  */
class ReadKnownSuite extends FunSuite:
  private type R[A] = Either[UtxoStateDefect, A]

  private val owner = TestLedger.key()
  private def readable(coin: Int): FlatTxOut = TestLedger.out(owner.address(), BigInt(coin))
  // Shelley reads neither: a multi-asset value, a coin outside `Word64`
  private val withAssets: FlatTxOut =
    FlatTxOut(
      owner.address(),
      FlatValue(1000000, Map(Bytes(Vector.fill[Byte](28)(1)) -> Map(Bytes.empty -> BigInt(1))))
    )
  private val negative: FlatTxOut = readable(-1)

  private def direct(stored: Map[TxIn, FlatTxOut]): R[UTxO[Shelley]] =
    ShelleyUtxo.readStored[R, Shelley](stored)

  private def read(out: FlatTxOut): TxOut[Shelley] =
    StoredTxOut.shelley.fromStored(out).fold(e => fail(s"$e"), identity)

  private def oneWay(
      known: Map[TxIn, (FlatTxOut, TxOut[Shelley])],
      stored: Vector[(TxIn, FlatTxOut)]
  ): R[UTxO[Shelley]] =
    ShelleyUtxo.readKnown[Shelley](known, stored).map(_._1)

  test("readable outputs, none read before, read as readStored reads them, in any order") {
    val stored = (1 to 12).toVector.map(i => TestLedger.txIn(i) -> readable(1000000 + i))
    val shared = readable(5000000)
    val withShared = stored ++ Vector(TestLedger.txIn(20) -> shared, TestLedger.txIn(21) -> shared)
    for seed <- 0 until 8 do
      val order = Random(seed).shuffle(withShared)
      assertEquals(oneWay(Map.empty, order), direct(withShared.toMap))
  }

  test(
    "an output read before for the very output the set holds is given as read; another is read"
  ) {
    val in = TestLedger.txIn(1)
    val held = readable(1000000)
    val earlier = read(held)
    val stale = (readable(7), read(readable(7)))
    val stored = Vector(in -> held, TestLedger.txIn(2) -> readable(2000000))
    val (utxo, fresh) =
      ShelleyUtxo
        .readKnown[Shelley](Map(in -> (held, earlier), TestLedger.txIn(2) -> stale), stored)
        .fold(e => fail(s"$e"), identity)
    assertEquals(utxo.unUTxO.get(in), Some(earlier))
    assertEquals(Right(utxo), direct(stored.toMap))
    assertEquals(fresh.keySet, Set(TestLedger.txIn(2)))
  }

  test("of several outputs the era does not read, the first in input order is the defect") {
    val bad =
      Vector(3, 9, 5).map(i => TestLedger.txIn(i)).zip(Vector(withAssets, negative, withAssets))
    val good = (1 to 10).toVector.map(i => TestLedger.txIn(100 + i) -> readable(1000000 + i))
    val stored = bad ++ good
    val expected = direct(stored.toMap)
    assert(expected.isLeft)
    for seed <- 0 until 8 do
      val order = Random(seed).shuffle(stored)
      assertEquals(oneWay(Map.empty, order), expected, s"seed $seed")
      // what was read before does not change which is first
      assertEquals(oneWay(Map(good.head._1 -> (good.head._2, read(good.head._2))), order), expected)
  }

  test("an output held under several inputs is read once, whether it reads or not") {
    val reads = new java.util.concurrent.atomic.AtomicInteger(0)
    val counting: StoredTxOut[Shelley] = new StoredTxOut[Shelley]:
      def toStored(out: TxOut[Shelley]): FlatTxOut = StoredTxOut.shelley.toStored(out)
      def storedValue(value: xyz.kd5ujc.scarab.ledger.era.Value[Shelley]): FlatValue =
        StoredTxOut.shelley.storedValue(value)
      private[ledger] def fromStored(out: FlatTxOut) =
        reads.incrementAndGet()
        StoredTxOut.shelley.fromStored(out)
    val sharedBad = (1 to 3).toVector.map(i => TestLedger.txIn(200 + i) -> withAssets)
    val shared = readable(3000000)
    val sharedGood = (1 to 3).toVector.map(i => TestLedger.txIn(300 + i) -> shared)
    val stored = sharedBad ++ sharedGood
    val result =
      ShelleyUtxo.readKnown[Shelley](Map.empty, Random(7).shuffle(stored))(using counting).map(_._1)
    assertEquals(reads.get(), 2)
    assertEquals(result, direct(stored.toMap))
  }
