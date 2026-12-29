// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import munit.FunSuite
import xyz.kd5ujc.scarab.ledger.EraDefaultReaders.*
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, Node, Value}
import xyz.kd5ujc.scarab.consensus.state.{MirrorClock, MirrorState, MirrorStep, Placement}
import xyz.kd5ujc.scarab.ledger.{
  Block,
  BlockFailure,
  ChainError,
  Header,
  LedgerDecodeError,
  Prepared
}
import xyz.kd5ujc.scarab.ledger.era.allegra.AllegraTxBody
import xyz.kd5ujc.scarab.ledger.era.mary.MaryTxBody
import xyz.kd5ujc.scarab.ledger.era.shelley.ShelleyTxBody
import xyz.kd5ujc.scarab.protocol.{Era, StateLayout}
import xyz.kd5ujc.scarab.ledger.era.rules.{
  AllegraBlockRun,
  MaryBlockRun,
  ShelleyBbodyPredFailure,
  ShelleyBlockRun
}
import xyz.kd5ujc.scarab.node.MirrorSteps.verdict
import xyz.kd5ujc.scarab.node.read.ErasStates

/** The node applies Shelley, Allegra and Mary blocks by their era rules (#85, stage 5's switch),
  * not by the flat rules: a recorded block of each era (`fixtures/eras`), applied by the node's
  * rules (`MirrorRules`) on the state before it with one input its first transaction spends taken
  * out of the UTxO set, is refused by the era's BBODY (`BlockFailure.ShelleyBbody`, `AllegraBbody`,
  * `MaryBbody`) with every failure it records; the flat rules would refuse it as a transaction's
  * failure (`BlockFailure.Tx`). The block itself, on the state it was recorded on, is admitted,
  * read as its era's rules read it (`Prepared.Shelley`, `Allegra`, `Mary`). A block its era's
  * reader refuses is refused for the reader's cause before the checks of its header.
  */
class ShelleySwitchSuite extends FunSuite:
  private val setup = ErasStates.setup
  private val samples = ErasStates.samples

  /** The first recorded block of `era` with a transaction, applied within its era, and the state
    * before it.
    */
  private def firstOf(era: Era): (Header.Shelley, Block.Shelley, Int) =
    samples.indices
      .drop(1)
      .collectFirst(Function.unlift { i =>
        (samples(i).block, samples(i - 1).era) match
          case (b: Block.Shelley, before)
              if b.era == era && before == era && b.transactions.nonEmpty =>
            Some((b.header, b, i))
          case _ => None
      })
      .getOrElse(fail(s"no $era block with a transaction"))

  private def applied(state: MirrorState, header: Header.Shelley, raw: Bytes) =
    MirrorRules
      .applyBlock(
        state,
        header,
        raw,
        setup.praos,
        setup.globals,
        setup.byronRules,
        setup.handOver,
        setup.byronHistory,
        xyz.kd5ujc.scarab.plutus.PlutusBackend.default
      )
      .verdict

  private def isEra(era: Era)(p: Prepared): Boolean = (era, p) match
    case (Era.Shelley, Prepared.Shelley(_)) => true
    case (Era.Allegra, Prepared.Allegra(_)) => true
    case (Era.Mary, Prepared.Mary(_))       => true
    case _                                  => false

  private def refused(era: Era): BlockFailure =
    val (header, block, i) = firstOf(era)
    val before = samples(i - 1).mirror
    val raw = ErasStates.raws(i)
    // the block as the node reads it, and admitted on the state it was recorded on
    val prepared = NodeRules.decodeShelley(raw, before.ext.layout.stateLayout)
    assert(prepared.exists(isEra(era)), s"$prepared")
    assert(MirrorSteps.block(setup, before, header, raw).isRight, s"$era block $i admitted")
    val bodyBytes = block.transactions.head.body
    val layout = StateLayout.Node11_1
    val spent = (block.era match
      case Era.Shelley =>
        ShelleyTxBody
          .decode(bodyBytes, layout)
          .map(b =>
            xyz.kd5ujc.scarab.ledger.era.EraTxBody.shelley
              .inputs[xyz.kd5ujc.scarab.ledger.era.TxLevel.Top](b)(using
                xyz.kd5ujc.scarab.ledger.era.EraTxBody.shelley.top
              )
              .head
          )
      case Era.Allegra =>
        AllegraTxBody
          .decode(bodyBytes, layout)
          .map(b =>
            xyz.kd5ujc.scarab.ledger.era.EraTxBody.allegra
              .inputs[xyz.kd5ujc.scarab.ledger.era.TxLevel.Top](b)(using
                xyz.kd5ujc.scarab.ledger.era.EraTxBody.allegra.top
              )
              .head
          )
      case Era.Mary =>
        MaryTxBody
          .decode(bodyBytes, layout)
          .map(b =>
            xyz.kd5ujc.scarab.ledger.era.EraTxBody.mary
              .inputs[xyz.kd5ujc.scarab.ledger.era.TxLevel.Top](b)(using
                xyz.kd5ujc.scarab.ledger.era.EraTxBody.mary.top
              )
              .head
          )
      case other => fail(s"unexpected era: $other")
    ).fold(e => fail(e.toString), identity)
    val missing = MirrorStep.mapUtxo(before)(_ -- Vector(spent))
    applied(missing, header, raw)
      .fold(identity, after => fail(s"$era block $i admitted without its input: $after"))

  /** A failure of the era's LEDGERS, embedded in BBODY's (`Shelley/Rules/Bbody.hs:109-136`,
    * cardano-ledger f649f975), which the missing input is.
    */
  private def ledgers[E <: xyz.kd5ujc.scarab.ledger.state.EraTag](
      f: ShelleyBbodyPredFailure[E]
  ): Boolean = f match
    case ShelleyBbodyPredFailure.LedgersFailure(_) => true
    case _                                         => false

  test("a Shelley block is refused by Shelley's era BBODY, not the flat rules") {
    refused(Era.Shelley) match
      case BlockFailure.ShelleyBbody(ShelleyBlockRun.Refusal.Failed(failures)) =>
        assert(failures.toChain.toVector.exists(ledgers), s"$failures")
      case other => fail(s"not Shelley's era BBODY's refusal: $other")
  }

  test("an Allegra block is refused by Allegra's era BBODY, not the flat rules") {
    refused(Era.Allegra) match
      case BlockFailure.AllegraBbody(AllegraBlockRun.Refusal.Failed(failures)) =>
        assert(failures.toChain.toVector.exists(ledgers), s"$failures")
      case other => fail(s"not Allegra's era BBODY's refusal: $other")
  }

  test("a Mary block is refused by Mary's era BBODY, not the flat rules") {
    refused(Era.Mary) match
      case BlockFailure.MaryBbody(MaryBlockRun.Refusal.Failed(failures)) =>
        assert(failures.toChain.toVector.exists(ledgers), s"$failures")
      case other => fail(s"not Mary's era BBODY's refusal: $other")
  }

  test("every recorded Shelley, Allegra and Mary block is read into its era's types") {
    val read = samples.indices.count { i =>
      samples(i).block match
        case b: Block.Shelley if Set(Era.Shelley, Era.Allegra, Era.Mary).contains(b.era) =>
          val layout = (if i == 0 then setup.mirrorStart else samples(i - 1).mirror).ext.layout
          val prepared = NodeRules.decodeShelley(ErasStates.raws(i), layout.stateLayout)
          assert(prepared.exists(isEra(b.era)), s"block $i: $prepared")
          true
        case _ => false
    }
    assert(read > 0)
  }

  // the era runs' clock is the flat rules' (`MirrorClock.of`), which the tick and the header checks
  // keep: Shelley's, Allegra's and Mary's rules take the era history as it is
  test("the era runs' clock is the flat rules' on every recorded Shelley, Allegra and Mary block") {
    val placement = Placement(setup.praos.geometry, setup.byronHistory, setup.praos.forks)
    val start = setup.globals.systemStart
    // the first block of each era among them, applied on a state of the era before
    val checked = samples.indices.drop(1).count { i =>
      samples(i).block match
        case b: Block.Shelley if Set(Era.Shelley, Era.Allegra, Era.Mary).contains(b.era) =>
          val state = samples(i - 1).mirror
          val h = b.header
          assertEquals(
            MirrorClock.forecast(start, state, placement, h.era, h.slot),
            MirrorClock.of(start, state, placement, h.era, h.slot),
            s"block $i"
          )
          true
        case _ => false
    }
    assertEquals(checked, 298)
  }

  // ---- a block the era's reader refuses ------------------------------------------------------

  private def items(n: Node): Vector[Node] = n.value match
    case Value.Arr(xs) => xs
    case other         => fail(s"not an array: $other")

  private def array(parts: Vector[Bytes]): Bytes =
    val n = parts.size
    assert(n < 24, s"$n items")
    parts.foldLeft(Bytes.fromArray(Array((0x80 + n).toByte)))(_ ++ _)

  /** `raw` with one witness set more than it has bodies: the reader reads every segment, then
    * refuses the counts (`Internal.hs:258-259`, cardano-ledger f649f975).
    */
  private def oneWitnessMore(raw: Bytes): Bytes =
    val outer = items(Cbor.decode(raw, Cbor.Limits.Unbounded).fold(e => fail(e.toString), identity))
    val block = items(outer(1))
    val witnesses = items(block(2)).map(_.original)
    val more = array(witnesses :+ witnesses.head)
    array(Vector(outer(0).original, array(block.map(_.original).updated(2, more))))

  test("a block its era's reader refuses is refused for the reader's cause before the header") {
    Vector(Era.Shelley, Era.Allegra, Era.Mary).foreach { era =>
      val (header, block, i) = firstOf(era)
      val before = samples(i - 1).mirror
      val bad = oneWitnessMore(ErasStates.raws(i))
      // the counts refused, as the block decoder refuses them too
      val counts = Block.decodeShelley(bad) match
        case Left(e @ ChainError.Decode(_, LedgerDecodeError.BodyWitnessCount(b, w))) =>
          assertEquals((b, w), (block.transactions.size, block.transactions.size + 1))
          BlockFailure.Decode(e)
        case other => fail(s"$era block $i: the block decoder's $other")
      // the block's own header announced: the reader's refusal
      assertEquals(applied(before, header, bad).left.toOption, Some(counts), s"$era block $i")
      // another block's header announced: still the reader's refusal, not the header's
      val other = samples(i + 1).block.header match
        case h: Header.Shelley => h
        case h                 => fail(s"not a Shelley-based header: $h")
      assertEquals(applied(before, other, bad).left.toOption, Some(counts), s"$era block $i")
      // control: the block as recorded under another header is refused for the header
      assertEquals(
        applied(before, other, ErasStates.raws(i)).left.toOption,
        Some(BlockFailure.HeaderDiffers),
        s"$era block $i"
      )
    }
  }
