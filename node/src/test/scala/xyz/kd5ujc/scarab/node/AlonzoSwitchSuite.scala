// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import munit.FunSuite
import xyz.kd5ujc.scarab.consensus.state.{MirrorClock, MirrorStep, Placement}
import xyz.kd5ujc.scarab.ledger.{Block, BlockFailure, Header, Prepared}
import xyz.kd5ujc.scarab.ledger.era.alonzo.AlonzoTxBody
import xyz.kd5ujc.scarab.ledger.era.babbage.BabbageTxBody
import xyz.kd5ujc.scarab.protocol.{Era, StateLayout}
import xyz.kd5ujc.scarab.ledger.era.rules.{
  AlonzoBbodyPredFailure,
  AlonzoBlockRun,
  BabbageBlockRun,
  ShelleyBbodyPredFailure
}
import xyz.kd5ujc.scarab.node.MirrorSteps.verdict
import xyz.kd5ujc.scarab.node.read.ErasStates

/** The node applies Alonzo and Babbage blocks by their era rules (#85, stage 4's switch), not by
  * the flat rules: a recorded block of each era, applied by the node's rules (`MirrorRules`) on the
  * state before it with one input its first transaction spends taken out of the UTxO set, is
  * refused by the era's BBODY (`BlockFailure.AlonzoBbody`, `BabbageBbody`) with every failure it
  * records; the flat rules would refuse it as a transaction's failure (`BlockFailure.Tx`). The
  * block itself, on the state it was recorded on, is admitted, read as its era's rules read it
  * (`Prepared.Alonzo`, `Prepared.Babbage`).
  */
class AlonzoSwitchSuite extends FunSuite:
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

  private def refused(era: Era): BlockFailure =
    val (header, block, i) = firstOf(era)
    val before = samples(i - 1).mirror
    val raw = ErasStates.raws(i)
    // the block as the node reads it, and admitted on the state it was recorded on
    val prepared = NodeRules.decodeShelley(raw, before.ext.layout.stateLayout)
    era match
      case Era.Alonzo =>
        assert(prepared.exists { case Prepared.Alonzo(_) => true; case _ => false }, s"$prepared")
      case _ =>
        assert(prepared.exists { case Prepared.Babbage(_) => true; case _ => false }, s"$prepared")
    assert(MirrorSteps.block(setup, before, header, raw).isRight, s"$era block $i admitted")
    val bodyBytes = block.transactions.head.body
    val layout = StateLayout.Node11_1
    val spent = (block.era match
      case Era.Alonzo  => AlonzoTxBody.decode(bodyBytes, layout).map(_.spendInputs.head)
      case Era.Babbage => BabbageTxBody.decode(bodyBytes, layout).map(_.spendInputs.head)
      case other       => fail(s"unexpected era: $other")
    ).fold(e => fail(e.toString), identity)
    val missing = MirrorStep.mapUtxo(before)(_ -- Vector(spent))
    MirrorRules
      .applyBlock(
        missing,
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
      .fold(identity, after => fail(s"$era block $i admitted without its input: $after"))

  /** A failure of the era's LEDGERS, embedded in BBODY's (`Alonzo/Rules/Bbody.hs:245-255`,
    * cardano-ledger f649f975), which the missing input is.
    */
  private def ledgers[E <: xyz.kd5ujc.scarab.ledger.state.EraTag](
      f: AlonzoBbodyPredFailure[E]
  ): Boolean = f match
    case AlonzoBbodyPredFailure.ShelleyInAlonzoBbodyPredFailure(
          ShelleyBbodyPredFailure.LedgersFailure(_)
        ) =>
      true
    case _ => false

  test("an Alonzo block is refused by Alonzo's era BBODY, not the flat rules") {
    refused(Era.Alonzo) match
      case BlockFailure.AlonzoBbody(AlonzoBlockRun.Refusal.Failed(failures)) =>
        assert(failures.toChain.toVector.exists(ledgers), s"$failures")
      case other => fail(s"not Alonzo's era BBODY's refusal: $other")
  }

  test("a Babbage block is refused by Babbage's era BBODY, not the flat rules") {
    refused(Era.Babbage) match
      case BlockFailure.BabbageBbody(BabbageBlockRun.Refusal.Failed(failures)) =>
        assert(failures.toChain.toVector.exists(ledgers), s"$failures")
      case other => fail(s"not Babbage's era BBODY's refusal: $other")
  }

  // the era run's clock is the flat rules' (`MirrorClock.of`), which the tick, the header checks and
  // the mempool's flat rules keep: Alonzo's run extends the era history at the block's slot itself
  test("the era runs' clock is the flat rules' on every recorded Alonzo and Babbage block") {
    val placement = Placement(setup.praos.geometry, setup.byronHistory, setup.praos.forks)
    val start = setup.globals.systemStart
    val checked = samples.indices.drop(1).count { i =>
      (samples(i).block, samples(i - 1).era) match
        case (b: Block.Shelley, before)
            if (b.era == Era.Alonzo || b.era == Era.Babbage) && before == b.era =>
          val state = samples(i - 1).mirror
          val h = b.header
          val horizon = MirrorClock.forecast(start, state, placement, h.era, h.slot).horizon
          val run =
            if b.era == Era.Alonzo then AlonzoBlockRun.clockOf(h.slot, start, horizon)
            else BabbageBlockRun.clockOf(h.slot, start, horizon)
          assertEquals(run, MirrorClock.of(start, state, placement, h.era, h.slot), s"block $i")
          true
        case _ => false
    }
    assert(checked > 0)
  }
