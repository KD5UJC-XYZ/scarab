// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era

import java.nio.file.{Files, Path}
import cats.data.Chain
import munit.FunSuite
import scala.jdk.CollectionConverters.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.state.{MirrorState, MirrorStep}
import xyz.kd5ujc.scarab.ledger.{
  Block,
  Horizon,
  PosixClock,
  SystemStart,
  TestLedger,
  Tx as FlatTx,
  TxEnv
}
import xyz.kd5ujc.scarab.ledger.era.PreConwayLedgerRun.Run
import xyz.kd5ujc.scarab.ledger.era.alonzo.AlonzoTx
import xyz.kd5ujc.scarab.ledger.era.babbage.BabbageTx
import xyz.kd5ujc.scarab.ledger.era.rules.{
  AlonzoLedgers,
  AlonzoUtxo,
  BabbageLedgers,
  BabbageUtxo,
  LedgersEnv,
  ShelleyLedgersEvent,
  ShelleyLedgersPredFailure,
  UtxoContext
}
import xyz.kd5ujc.scarab.ledger.rules.{EraNes, Globals, PreConway, RuleT, Sts, Tick}
import xyz.kd5ujc.scarab.ledger.state.{
  Alonzo,
  Babbage,
  EraTag,
  LedgerState,
  NewEpochState,
  ShelleyBasedEra,
  SlotNo
}
import xyz.kd5ujc.scarab.node.{MirrorSteps, NodeSetup}
import xyz.kd5ujc.scarab.plutus.ScriptEvaluator
import xyz.kd5ujc.scarab.protocol.{Era as ProtocolEra, ReferenceBuild, StateLayout}

/** The LEDGERS of era `E` on the era types against the flat LEDGERS, on the blocks of the era of
  * the era-walking captures (`fixtures/eras` and `fixtures/chain-dep`, each replayed from genesis
  * by the node's rules): each block whose chain was in the era before it, on the state the block's
  * slot ticks the one before to, under each validation policy, the two rules giving the same ledger
  * state after, which is the state the node's block rules left; the blocks, those judged and their
  * transactions counted. The epoch information is one era from the start that never ends
  * ([[BabbageRecorded.covering]]), from the ledger's system start, as the era annotates its
  * transactions through it, and the flat rules are given the same clock.
  */
abstract class PreConwayLedgersBlocksSuite[E <: EraTag](
    name: String,
    protocolEra: ProtocolEra,
    counts: Map[String, (Int, Int, Int)]
)(using sbe: ShelleyBasedEra[E], pre: PreConway[E])
    extends FunSuite
    with xyz.kd5ujc.scarab.ledger.FlatRulesRecorded:
  protected def recordingName: String = s"ledgers-blocks-${name.toLowerCase}.jsonl"
  private def right[A](what: String)(e: Either[?, A]): A = e.fold(x => fail(s"$what: $x"), identity)

  /** The era's LEDGERS on the transactions `txs` from `state`: the state after, the governance
    * state written back to its record; a refusal or a defect fails the suite.
    */
  protected def eraLedgers(
      globals: Globals,
      env: LedgersEnv[E],
      state: LedgerState[E],
      txs: Vector[Block.Transaction],
      ctx: TxEnv,
      context: UtxoContext[E]
  ): LedgerState[E]

  /** The parameters of the era in the node's record. */
  protected def pparamsOf(state: LedgerState[E]): PParams[E]

  /** UTXO's context of the era under `validation`, on the epoch information `epochInfo`. */
  protected def contextOf(
      globals: Globals,
      start: SystemStart,
      epochInfo: Horizon,
      validation: TxEnv.Validation
  ): UtxoContext[E]

  /** The clock the era's LEDGERS annotates through at `slot`, which the flat rules are given. */
  protected def clockOf(start: SystemStart, epochInfo: Horizon, slot: BigInt): PosixClock

  private def lines(path: Path): Vector[Bytes] =
    Files
      .readAllLines(path)
      .asScala
      .toVector
      .map(_.trim)
      .filter(_.nonEmpty)
      .map(l => right(s"$path")(Bytes.fromHex(l)))

  private def nesOf(m: MirrorState): Option[NewEpochState[E]] =
    MirrorStep.nesOf(m) match
      case Some(i: EraNes.InEra[e]) => NewEpochState.retype(i.era, sbe)(i.nes)
      case _                        => None

  private final case class Judged(
      block: Int,
      slot: BigInt,
      ticked: NewEpochState[E],
      after: NewEpochState[E],
      txs: Vector[Block.Transaction]
  )

  /** The capture in `dir` replayed: the blocks of the era, and each judged with its states. */
  private def capture(dir: String): (Globals, Int, Vector[Judged]) =
    val setup =
      right(dir)(NodeSetup.fromDirectory(ReferenceBuild.Release11_1)(Path.of(dir, "genesis")))
    val globals = Globals(setup.globals, setup.geometry)
    val (_, ofEra, judged) =
      lines(Path.of(dir, "blocks.hex")).zipWithIndex.foldLeft(
        (setup.mirrorStart, 0, Vector.empty[Judged])
      ) { case ((state, n, acc), (raw, i)) =>
        val block = right(s"$dir block $i")(Block.decode(raw, setup.geometry.byron.epochSlots))
        val next = right(s"$dir block $i")(MirrorSteps.block(setup, state, block.header, raw))
        block match
          case b: Block.Shelley if b.era == protocolEra =>
            val slot = right("slot")(SlotNo.fromBigInt(b.header.slot))
            val kept = for
              before <- nesOf(state)
              after <- nesOf(next)
            yield Judged(
              i,
              b.header.slot,
              right(s"$dir block $i tick")(Sts(Tick.sts[E])(globals, (), before, slot)),
              after,
              b.transactions
            )
            (next, n + 1, acc ++ kept)
          case _ => (next, n, acc)
      }
    (globals, ofEra, judged)

  private val policies = Vector(TxEnv.Validation.All, TxEnv.Validation.NonStatic)

  Vector("fixtures/eras", "fixtures/chain-dep").foreach { dir =>
    recordedTest(dir, s"$name's blocks of $dir: the era LEDGERS gives the flat LEDGERS's state") {
      val (globals, ofEra, judged) = capture(dir)
      val start = globals.systemStart
      val epochInfo = BabbageRecorded.covering(globals)
      assertEquals(
        (ofEra, judged.size, judged.map(_.txs.size).sum),
        counts(dir),
        "blocks of the era, judged, and their transactions"
      )
      for
        j <- judged
        validation <- policies
      do
        val what = s"$dir block ${j.block} ($validation)"
        val ls = j.ticked.es.ls
        val epoch = j.ticked.epoch
        val ctx = TestLedger.env.copy(
          slot = j.slot,
          epoch = epoch.toBigInt,
          network = globals.networkId.wire,
          firstSlotNextEpoch = globals.firstSlot(epoch.toBigInt + 1),
          stabilityWindow = globals.stabilityWindow,
          updateQuorum = globals.quorum,
          clock = Some(clockOf(start, epochInfo, j.slot)),
          validation = validation,
          referenceBuild = ReferenceBuild.Release11_1
        )
        val flat = PreConwayLedgerRun
          .flatLedgers[E](
            globals,
            ctx,
            j.ticked.es.chainAccount,
            ls,
            j.txs.map(t => right(s"$what flat")(FlatTx.fromBlock(t, protocolEra)))
          )
          .fold(e => fail(s"$what: flat refused $e"), _.state)
        // the node's state after the block, its UTxO set compared as a map (the node's tables
        // keep how they were written)
        val (a, b) = (flat.utxo, j.after.es.ls.utxo)
        assertEquals(a.utxo.utxo.toMap, b.utxo.utxo.toMap, s"$what: the node's UTxO set")
        assertEquals(a.copy[E](utxo = b.utxo), b, s"$what: the node's UTxO state")
        assertEquals(flat.cert, j.after.es.ls.cert, s"$what: the node's certificate state")
        val era = eraLedgers(
          globals,
          LedgersEnv[E](j.slot, epoch, pparamsOf(ls), j.ticked.es.chainAccount),
          ls,
          j.txs,
          ctx,
          contextOf(globals, start, epochInfo, validation)
        )
        assertEquals(era, flat, what)
        recordedAs(what, Vector(FlatRuleCells.admitted(era)))
    }
  }

/** Babbage's LEDGERS on the captures' Babbage blocks. */
class BabbageLedgersBlocksSuite
    extends PreConwayLedgersBlocksSuite[Babbage](
      "Babbage",
      ProtocolEra.Babbage,
      Map("fixtures/eras" -> (188, 187, 2), "fixtures/chain-dep" -> (196, 195, 2))
    ):
  private val run = Run[Babbage, ShelleyLedgersPredFailure[Babbage], ShelleyLedgersEvent[Babbage]]

  protected def pparamsOf(state: LedgerState[Babbage]): PParams[Babbage] =
    PParams[Babbage](
      babbage.BabbagePParams
        .fromStored(state.utxo.gov.curPParams)
        .fold(e => fail(s"parameters: $e"), identity)
    )

  protected def contextOf(
      globals: Globals,
      start: SystemStart,
      epochInfo: Horizon,
      validation: TxEnv.Validation
  ): UtxoContext[Babbage] =
    UtxoContext[Babbage](
      globals.networkId,
      start,
      epochInfo,
      validation,
      BabbageUtxo.injectShelleyFailure(ReferenceBuild.Release11_1)
    )

  protected def clockOf(start: SystemStart, epochInfo: Horizon, slot: BigInt): PosixClock =
    PosixClock.Forecast(start, epochInfo)

  protected def eraLedgers(
      globals: Globals,
      env: LedgersEnv[Babbage],
      state: LedgerState[Babbage],
      txs: Vector[Block.Transaction],
      ctx: TxEnv,
      context: UtxoContext[Babbage]
  ): LedgerState[Babbage] =
    import RuleT.given
    import run.given
    given ScriptEvaluator[run.F] = run.evaluating(ctx.evaluator)
    given Phase2Deferral[run.F, Babbage] = Phase2Deferral.now
    val typed = txs.map(t =>
      BabbageTx.decode(t, StateLayout.Node11_1).fold(e => fail(s"Babbage's decoder: $e"), identity)
    )
    val gov = ShelleyGovStateRecord
      .fromStored[Babbage](state.utxo.gov)
      .fold(e => fail(s"governance state: $e"), identity)
    run
      .judge(globals, (state, gov, Chain.empty), RuleT.Policy.Accumulate)(
        BabbageLedgers.ledgersTransition[run.F](env, typed, context, ctx.verdicts, ctx.decoder)
      )
      .fold(
        d => fail(s"defect $d"),
        _.fold(
          fs => fail(s"refused $fs"),
          (ls, g, _) =>
            (
              ls.copy[Babbage](utxo =
                ls.utxo
                  .copy[Babbage](gov =
                    ShelleyGovStateRecord.toStored[Babbage](
                      g,
                      state.utxo.gov,
                      xyz.kd5ujc.scarab.ledger.state.Word64.fromUnsigned(5L)
                    )
                  )
              )
            )
        )
      )

/** Alonzo's LEDGERS on the captures' Alonzo blocks, the epoch information extended linearly from
  * each block's slot as Alonzo's LEDGERS extends it.
  */
class AlonzoLedgersBlocksSuite
    extends PreConwayLedgersBlocksSuite[Alonzo](
      "Alonzo",
      ProtocolEra.Alonzo,
      Map("fixtures/eras" -> (192, 191, 2), "fixtures/chain-dep" -> (198, 197, 2))
    ):
  private val run = Run[Alonzo, ShelleyLedgersPredFailure[Alonzo], ShelleyLedgersEvent[Alonzo]]

  protected def pparamsOf(state: LedgerState[Alonzo]): PParams[Alonzo] =
    PParams[Alonzo](
      alonzo.AlonzoPParams
        .fromStored(state.utxo.gov.curPParams)
        .fold(e => fail(s"parameters: $e"), identity)
    )

  protected def contextOf(
      globals: Globals,
      start: SystemStart,
      epochInfo: Horizon,
      validation: TxEnv.Validation
  ): UtxoContext[Alonzo] =
    UtxoContext[Alonzo](
      globals.networkId,
      start,
      epochInfo,
      validation,
      AlonzoUtxo.injectShelleyFailure(ReferenceBuild.Release11_1)
    )

  protected def clockOf(start: SystemStart, epochInfo: Horizon, slot: BigInt): PosixClock =
    PosixClock.Extended(slot, PosixClock.Forecast(start, epochInfo))

  protected def eraLedgers(
      globals: Globals,
      env: LedgersEnv[Alonzo],
      state: LedgerState[Alonzo],
      txs: Vector[Block.Transaction],
      ctx: TxEnv,
      context: UtxoContext[Alonzo]
  ): LedgerState[Alonzo] =
    import RuleT.given
    import run.given
    given ScriptEvaluator[run.F] = run.evaluating(ctx.evaluator)
    given Phase2Deferral[run.F, Alonzo] = Phase2Deferral.now
    val typed = txs.map(t =>
      AlonzoTx.decode(t, StateLayout.Node11_1).fold(e => fail(s"Alonzo's decoder: $e"), identity)
    )
    val gov = ShelleyGovStateRecord
      .fromStored[Alonzo](state.utxo.gov)
      .fold(e => fail(s"governance state: $e"), identity)
    run
      .judge(globals, (state, gov, Chain.empty), RuleT.Policy.Accumulate)(
        AlonzoLedgers.alonzoLedgersTransition[run.F](env, typed, context, ctx.verdicts, ctx.decoder)
      )
      .fold(
        d => fail(s"defect $d"),
        _.fold(
          fs => fail(s"refused $fs"),
          (ls, g, _) =>
            (
              ls.copy[Alonzo](utxo =
                ls.utxo
                  .copy[Alonzo](gov =
                    ShelleyGovStateRecord.toStored[Alonzo](
                      g,
                      state.utxo.gov,
                      xyz.kd5ujc.scarab.ledger.state.Word64.fromUnsigned(5L)
                    )
                  )
              )
            )
        )
      )
