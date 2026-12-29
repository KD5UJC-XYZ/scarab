// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus

import munit.FunSuite
import xyz.kd5ujc.scarab.ledger.EraDefaultReaders.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.state.PBftState
import xyz.kd5ujc.scarab.ledger.{Block, ByronChainError}
import xyz.kd5ujc.scarab.ledger.byron.*
import xyz.kd5ujc.scarab.ledger.byron.ByronTestKit.*
import xyz.kd5ujc.scarab.ledger.byron.ByronTestKit.Cb.*

/** The size of a Byron epoch-boundary block is at most 2,000,000 bytes, whatever the adopted
  * `maxBlockSize` (`updateChainBoundary`, `Chain/Block/Validation.hs:289-291`, cardano-ledger
  * f649f975), counted over the block itself: from after the head of the list it is wrapped in and
  * the word that marks it as a boundary block, however that word is encoded (`boundaryBlockLength`,
  * `Chain/Block/Block.hs:413-418, 483-497`). #937.
  */
class ByronBoundaryBlockSizeSuite extends FunSuite:
  private val holder = key()
  private val genesis = ByronTestKit.genesis(
    Vector.fill(4)(key()),
    Vector.fill(4)(key()),
    nonAvvm = Vector(address(holder, Some(Magic)) -> BigInt(10000000))
  )
  private val config = ByronLedger.Config(genesis, requiresNetworkMagic = true)
  private val tip = ByronTip(Bytes(Vector.fill(32)(0x44.toByte)), 4, 4 * config.epochSlots, true)

  /** The mark of a boundary block, the word 0, as the chain has it. */
  private val shortest: Bytes = uint(0)

  /** The same word in two bytes, which the reference's `decodeWord` reads as well (`decCBOR @Word`,
    * `Chain/Block/Block.hs:416-418`, and `Cardano/Ledger/Binary/Decoding/DecCBOR.hs:145-147`,
    * cardano-ledger f649f975).
    */
  private val wider: Bytes = ByronCbor.of(0x18, 0x00)

  /** The bytes of a boundary block, as the chain holds them, whose body is one byte string of
    * `padding` bytes, marked as one by `mark`.
    */
  private def boundary(padding: Int, mark: Bytes = shortest): Bytes =
    val header = arr(
      uint(Magic),
      bytes(tip.hash),
      bytes(Bytes(Vector.fill(32)(0x22.toByte))),
      arr(ByronCbor.uint(6), arr(uint(1))),
      arr(map())
    )
    val body = indef(bytes(Bytes.fromArray(new Array[Byte](padding))))
    arr(mark, arr(header, body, arr(map())))

  private def decoded(raw: Bytes): Block.Byron =
    Block.decode(raw, config.epochSlots).fold(e => fail(e.toString), identity) match
      case b: Block.Byron => b
      case _              => fail("not a Byron block")

  /** The bytes of a boundary block itself that are not its padding, for a padding past 65,535
    * bytes.
    */
  private val around = boundary(100000).size - 2 - 100000

  private def applied(size: Int, maxBlockSize: BigInt, mark: Bytes = shortest) =
    val raw = boundary(size - around, mark)
    val block = decoded(raw)
    // the list's head and the mark are not of its size
    assertEquals((block.size, raw.size), (size, size + 1 + mark.size))
    val initial = ByronLedger.initial(config).fold(e => fail(e.toString), identity)
    val adopted = initial.copy(update =
      initial.update.copy(adoptedParams =
        initial.update.adoptedParams.copy(maxBlockSize = maxBlockSize)
      )
    )
    ByronRules
      .update(
        ByronRules.State(Some(tip), adopted, PBftState.empty),
        block,
        ByronRulesConfig(config, 0.6, None)
      )
      .map(_._1.tip.map(_.slot))

  test("a boundary block of 2,000,000 bytes is applied, one of 2,000,001 is refused") {
    // a smaller adopted size does not refuse the first, a larger one does not admit the second
    for adopted <- Vector(BigInt(1000), BigInt(4000000)) do
      assertEquals(applied(2000000, adopted), Right(Some(6 * config.epochSlots)))
      assertEquals(
        applied(2000001, adopted),
        Left(ByronChainError.Ledger(ByronError.BlockTooLarge(2000000, 2000001)))
      )
    // the size is the block's own, however long its mark is
    assertEquals(applied(2000000, 1000, wider), Right(Some(6 * config.epochSlots)))
  }
