// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus

import munit.FunSuite
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.ledger.{Fixtures, Header, HeaderError, HeaderStructureProblem, Unsigned}
import xyz.kd5ujc.scarab.protocol.Era

/** The number, the slot and the previous hash a header must have after each kind of parent: the
  * Byron instance of `BasicEnvelopeValidation` (`Byron/Ledger/HeaderValidation.hs:38-54`) and the
  * hard-fork combinator's between eras (`HardFork/Combinator/Block.hs:236-277`),
  * ouroboros-consensus 82ecba32.
  */
class HeaderEnvelopeSuite extends FunSuite:
  import HeaderEnvelope.Parent

  private def hash(byte: Int): Bytes = Bytes(Vector.fill(32)(byte.toByte))
  private val genesis = hash(1)
  private val parent = BlockRef(20, hash(2), 7)

  private def byron(boundary: Boolean, slot: Int, number: BigInt, previous: Bytes): Header =
    val raw = Bytes(s"$boundary-$slot-$number".getBytes.toVector)
    Header.Byron(
      raw,
      Blake2b.hash256.hash(raw),
      boundary,
      slot / 10,
      slot % 10,
      10,
      number,
      Some(previous),
      Unsigned.from[Unsigned.Width.W32](1).getOrElse(fail("size hint"))
    )

  private def shelley(slot: Int, number: BigInt): Header =
    Fixtures.header(number, slot, Some(parent.hash)) match
      case h: Header.Shelley => h.copy(era = Era.Shelley)
      case other             => fail(s"$other")

  private def check(
      previous: Option[BlockRef],
      parent: Parent,
      header: Header
  ): Either[HeaderError, Unit] =
    HeaderEnvelope.check(HeaderCheckpoints.empty)(previous, header, parent)

  private def refused(problem: HeaderStructureProblem): Either[HeaderError, Unit] =
    Left(HeaderError.Structure(problem))

  /** The next header by number and slot, and what its parent is; with it, the number and the least
    * slot the reference expects.
    */
  private val table: Vector[(String, Parent, (Int, BigInt) => Header, BigInt, Int)] =
    val main = byron(boundary = false, _, _, parent.hash)
    val boundary = byron(boundary = true, _, _, parent.hash)
    Vector(
      ("main after main", Parent.ByronMain, main, 8, 21),
      ("boundary after main", Parent.ByronMain, boundary, 7, 21),
      ("main after boundary", Parent.ByronBoundary, main, 8, 20),
      ("boundary after boundary", Parent.ByronBoundary, boundary, 8, 21),
      ("Shelley after main", Parent.ByronMain, shelley, 8, 21),
      ("Shelley after boundary", Parent.ByronBoundary, shelley, 8, 21),
      ("Shelley after Shelley", Parent.ShelleyBased, shelley, 8, 21),
      ("main after Shelley", Parent.ShelleyBased, main, 8, 21),
      ("boundary after Shelley", Parent.ShelleyBased, boundary, 8, 21)
    )

  table.foreach { (name, kind, header, number, slot) =>
    test(s"$name: number $number, from slot $slot") {
      val at = (s: Int, n: BigInt) => check(Some(parent), kind, header(s, n))
      assertEquals(at(slot, number), Right(()))
      assertEquals(at(slot + 9, number), Right(()))
      assertEquals(
        at(slot - 1, number),
        refused(HeaderStructureProblem.SlotNumber(slot - 1, slot))
      )
      Vector(number - 1, number + 1).foreach(n =>
        assertEquals(at(slot, n), refused(HeaderStructureProblem.BlockNumber(n, number)))
      )
    }
  }

  test("a Byron chain starts with a boundary block: a main header names a block, never genesis") {
    assertEquals(check(None, Parent.ByronMain, byron(boundary = true, 0, 0, genesis)), Right(()))
    assertEquals(
      check(None, Parent.ByronMain, byron(boundary = false, 0, 0, genesis)),
      refused(HeaderStructureProblem.PreviousHash(Some(genesis), None))
    )
  }
