// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era

import java.nio.file.{Files, Path}
import cats.data.Chain
import cats.mtl.{Raise, Stateful, Tell}
import cats.syntax.all.*
import monocle.Lens
import scala.collection.immutable.SortedSet
import scala.jdk.CollectionConverters.*
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, Node, Value}
import xyz.kd5ujc.scarab.consensus.state.{MirrorState, MirrorStep}
import xyz.kd5ujc.scarab.node.ntc.FlatRecordings
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.ledger.{
  Block as FlatBlock,
  BlockFailure,
  EnvelopeError,
  Horizon,
  PlutusCase,
  PlutusStats,
  PosixClock,
  ProtocolParams,
  SystemStart,
  TestLedger,
  TranslationError,
  TxEnv,
  TxIn,
  V1ContextRefusal,
  Verdicts
}
import xyz.kd5ujc.scarab.ledger.era.IsPhase2Valid
import xyz.kd5ujc.scarab.ledger.era.PreConwayLedgerRun.Defect
import xyz.kd5ujc.scarab.ledger.era.dijkstra.DijkstraImpBatch as B
import xyz.kd5ujc.scarab.ledger.era.rules.{
  AlonzoBbodyPredFailure,
  AlonzoUtxosPredFailure,
  AlonzoRuleDefect,
  AlonzoBlockRun,
  AlonzoEraBbody,
  AlonzoUtxo,
  BabbageBlockRun,
  BabbageUtxo,
  BbodyEnv,
  BbodyEvent,
  BbodyPredFailure,
  ShelleyBbodyPredFailure,
  EraPhase2,
  ShelleyBbodyState,
  UtxoContext
}
import xyz.kd5ujc.scarab.ledger.rules.{
  EraBlock,
  EraNes,
  Globals,
  Judgment,
  RuleT,
  TxDependencies,
  contramap,
  focus
}
import xyz.kd5ujc.scarab.ledger.state.{
  Alonzo,
  Babbage,
  BlocksMade,
  Build,
  EraTag,
  KeyHash,
  LedgerState,
  NewEpochState,
  ShelleyBasedEra,
  UtxoTables,
  Word64
}
import xyz.kd5ujc.scarab.network.FailsOnUncaught
import xyz.kd5ujc.scarab.node.{MirrorSteps, NodeSetup, ScriptsAhead, ScriptsAheadEras}
import xyz.kd5ujc.scarab.plutus.{EvalRequest, ExUnits, ScarabEvaluator, ScriptEvaluator}
import xyz.kd5ujc.scarab.protocol.{Era as ProtocolEra, ReferenceBuild, StateLayout}
import xyz.kd5ujc.scarab.uplc.PlutusData

/** Alonzo's and Babbage's BBODY on the era types, run as the node would apply their blocks
  * (`AlonzoBlockRun`, `BabbageBlockRun`; `Alonzo/Rules/Bbody.hs:169-214`, cardano-ledger f649f975),
  * held to what the flat BBODY the node applied them with before stage 5 (`EraBlock.body`, the flat
  * `ShelleyBbody`, since deleted) gave on the same state, as it was recorded before its deletion
  * (`fixtures/pre-conway-flat-blocks`, [[FlatBlockRecordings]]), the era run serial and prepared,
  * its prepared plan's result the serial run's:
  *   - every block of the era of the era-walking captures (`fixtures/eras` and
  *     `fixtures/chain-dep`, each replayed from genesis by the node's rules), and, at Alonzo,
  *     Preview's first 20 blocks from Origin (`fixtures/preview/alonzo-first-20.hex`, replayed from
  *     Preview's genesis), each on the state the node ticks it to, under the 11.1 and the 11.2
  *     builds: the same verdict, the same ledger state after (the governance state written back to
  *     the node's record), blocks made and phase-2 counters; and the era's BBODY itself as the flat
  *     BBODY under both validation policies (the block run validates every check, as `applyBlock`
  *     's `ValidateAll` does);
  *   - blocks built of the V1-context submissions the reference accepted
  *     (`fixtures/reference/v1-context`, Plutus scripts run), on their states: the same, the
  *     scripts counted, and observed through the run's own clock whatever its caller gives;
  *   - blocks of two V1 script transactions built in the era's forms, the later spending the
  *     earlier's output and, at Babbage, the collateral return of the earlier flagged invalid: the
  *     same both ways, and the prepared plan's batches the later's scripts after the earlier's;
  *   - refusals crafted from a recorded block's bytes: another declared body hash, another declared
  *     size, both (the era's failures whole and in the reference's order, the flat rule's the first
  *     of them), and a built block's units past `maxBlockExUnits`; and what BBODY does not check,
  *     which the consensus envelope does (the header's protocol version, the body's size against
  *     the parameters' limit), admitted by both BBODYs and refused or not by the node's envelope as
  *     the reference's TPraos and Praos envelopes are.
  *
  * A refusal is compared in the node's form: the body's size or hash `BodyCommitment`, the units
  * `BlockExUnitsTooBig`, a failure of LEDGERS as one of LEDGERS's. The era run records every
  * failure; the flat BBODY stopped at its first, the era run's last (#85).
  */
abstract class PreConwayBbodySuite[E <: EraTag, H](
    name: String,
    protocolEra: ProtocolEra,
    counts: Map[String, Int],
    sizeField: Int,
    preview: Vector[String]
)(using
    sbe: ShelleyBasedEra[E],
    govIs: xyz.kd5ujc.scarab.ledger.state.GovState[E] =:=
      xyz.kd5ujc.scarab.ledger.state.ShelleyGovState
) extends FailsOnUncaught,
      FlatBlockRecorded:
  protected def ok[A](what: String)(e: Either[?, A]): A = e.fold(x => fail(s"$what: $x"), identity)

  protected def recordingName: String = s"pre-conway-bbody-${name.toLowerCase}.jsonl"

  private val builds = Vector(ReferenceBuild.Release11_1, ReferenceBuild.Release11_2)
  private val policies = Vector(TxEnv.Validation.All, TxEnv.Validation.NonStatic)

  // ---- what each era gives -----------------------------------------------------------------

  /** A block's result as the suite compares it: its failures in the era's order, or the ledger
    * state and blocks made after it with its counters, if the way counts them.
    */
  /** The era run on a block: serially, prepared (its jobs run last batch first), the places of the
    * transactions whose scripts each batch of the prepared plan runs, and whether the block is
    * prepared at all (`preparable`).
    */
  protected final case class Ran(
      serial: Norm,
      planned: Norm,
      batches: Vector[Vector[Int]],
      preparable: Boolean
  )

  protected enum Norm:
    /** The run stopped on the node's defect, before any failure was recorded. */
    case Stopped(defect: AlonzoRuleDefect)

    /** The rules ran to the end of the block and recorded `failures` (`Refusal.Failed`). */
    case Refused(failures: Vector[AlonzoBbodyPredFailure[E]])

    /** The rules recorded `failures`, then the defect `defect` stopped the run (`Refusal.Stopped`).
      */
    case Halted(failures: Vector[AlonzoBbodyPredFailure[E]], defect: AlonzoRuleDefect)
    case Applied(ls: LedgerState[E], made: BlocksMade, plutus: Option[PlutusStats])

  /** The era's phase-2 observations and the class of its block bodies. */
  protected def phase2: EraPhase2[E]
  protected def bodies: xyz.kd5ujc.scarab.ledger.era.EraBlockBody[E]
  protected def shelleyBodies: xyz.kd5ujc.scarab.ledger.era.ShelleyEraTxBody[E]

  private def caseUpdates(c: Case): Vector[xyz.kd5ujc.scarab.ledger.Update] =
    val p2 = phase2
    bodies
      .txSeqBlockBody(decodeBlock(c.raw, layoutOf(c)).blockBody)
      .flatMap(tx =>
        shelleyBodies
          .keptUpdate(p2.eraTx.body[TxLevel.Top](tx)(using p2.eraTx.bodyOf.top))
          .map(_.stored)
      )

  /** The recorded transactions of the era, from the slice suites' corpora: the V1-context
    * submissions, the refusal corpora's cases and the forecast-horizon cases.
    */
  protected def recordedTxs: Vector[(String, Tx[TxLevel.Top, E])]
  protected def bodyBytes(tx: Tx[TxLevel.Top, E]): Bytes
  protected def returningCollateralParts: Vector[(String, FlatBlock.Transaction)]
  protected def hasRefInputsInRecorded: Boolean

  /** The block `raw` in the era's types. */
  protected def decodeBlock(raw: Bytes, layout: StateLayout): Block[H, E]

  /** The parameters of the era in the node's record of `ls`. */
  protected def pparamsOf(ls: LedgerState[E]): PParams[E]

  /** The clock the era's LEDGERS annotates through at `slot`. */
  protected def clockOf(start: SystemStart, horizon: Horizon, slot: BigInt): PosixClock

  /** The era's block run on `block`: prepared with its jobs run last batch first, its plan
    * resolved, then serially; `posix` the translation its caller gives, the observations its
    * observer is told, and its scripts run by `evaluator`.
    */
  protected def eraRun(
      globals: Globals,
      env: BbodyEnv[E],
      block: Block[H, E],
      start: SystemStart,
      horizon: Horizon,
      state: ShelleyBbodyState[E],
      posix: BigInt => Either[TranslationError, BigInt],
      observe: Option[EraPhase2.Observation[E] => Unit],
      evaluator: ScriptEvaluator[cats.Id] = ScarabEvaluator.default,
      ahead: ContextsAhead[E] = ContextsAhead.none[E]
  ): Ran

  /** The block `block` (of the flat reading `envelope`) as the node's speculator plans it on the
    * state `nes` with the clock `clock` (`ScriptsAheadEras.era`, #1499), the era's parameters read
    * as it reads them.
    */
  protected def speculatedAhead(
      clock: PosixClock,
      nes: NewEpochState[E],
      envelope: FlatBlock.Shelley,
      block: Block[H, E]
  ): Option[ScriptsAhead.Scripts]

  /** The contexts a collection of the speculator's holds, if of this era. */
  protected def contextsOf(collection: ScriptsAhead.Collection): Option[KeptContexts[E]]

  /** The era's BBODY on `block` at the root under `context`, every failure recorded, the governance
    * state written back to the node's record.
    */
  protected def eraBbody(
      globals: Globals,
      env: BbodyEnv[E],
      block: Block[H, E],
      context: UtxoContext[E],
      state: ShelleyBbodyState[E],
      ctx: TxEnv
  ): Norm

  /** UTXO's context of the era under `validation`. */
  protected def contextOf(
      globals: Globals,
      start: SystemStart,
      horizon: Horizon,
      validation: TxEnv.Validation,
      build: ReferenceBuild
  ): UtxoContext[E]

  /** The V1-context submissions the reference accepted, each with the state it was judged on, its
    * network, slot and clock.
    */
  protected def accepted: Vector[
    (String, NewEpochState[E], Globals, BigInt, FlatBlock.Transaction, PosixClock, Horizon)
  ]

  /** The V1-context submissions the reference refused, each as [[accepted]], with the submission
    * and the text of the reference's refusal.
    */
  protected def refused: Vector[
    (
        (String, NewEpochState[E], Globals, BigInt, FlatBlock.Transaction, PosixClock, Horizon),
        PlutusCase,
        String
    )
  ]

  /** UTXOS's failure a failure of the era's BBODY holds, if it holds one. */
  protected def utxosOf(f: AlonzoBbodyPredFailure[E]): Option[AlonzoUtxosPredFailure[E]]

  /** The context error a failure to collect holds, as the flat rules name it, if it holds one. */
  protected def translationOf(e: CollectError[E]): Option[TranslationError]

  /** The protocol version at which the era's stored decentralisation parameter is or is not its
    * `ppDG` (Alonzo's at 7, which is still the parameter; Babbage's at 6, which is zero), and
    * whether a block in an overlay slot is then counted for its issuer.
    */
  protected def overlayMajor: Int
  protected def overlayCounted: Boolean

  /** The forecast-horizon corpus's cases, each with the state it was judged on (its ledger state in
    * a new-epoch state of the era), its network, slot, transaction and clock.
    */
  protected def horizonCases: Vector[
    (String, NewEpochState[E], Globals, BigInt, FlatBlock.Transaction, PosixClock, Horizon)
  ]

  /** A header body's fields with the protocol version's major `major`, its minor kept. */
  protected def withMajor(fields: Vector[Bytes], major: Int): Vector[Bytes]

  /** The envelope's verdict on a header of major 12 over the parameters `pp`: TPraos checks the
    * header's version against the node's highest (`Shelley/Protocol/TPraos.hs:66-76`), Praos the
    * parameters' (`Shelley/Protocol/Praos.hs:59-74`, ouroboros-consensus 808e4005).
    */
  protected def expectedEnvelope(pp: ProtocolParams): Either[EnvelopeError, Unit]

  /** The envelope's verdict on a recorded header over parameters of major 12. */
  protected def expectedLedgerEnvelope: Either[EnvelopeError, Unit]

  // ---- the two BBODYs on one state ---------------------------------------------------------

  /** A block to judge: its bytes, the state it is judged on, the network's rules and its clock. */
  private final case class Case(
      what: String,
      raw: Bytes,
      ticked: NewEpochState[E],
      globals: Globals,
      transition: xyz.kd5ujc.scarab.ledger.rules.Hfc.Transition,
      start: SystemStart,
      horizon: Horizon,
      layout: StateLayout
  ):
    lazy val flat: FlatBlock.Shelley = FlatBlock.decodeShelley(raw) match
      case Right(b: FlatBlock.Shelley) => b
      case other                       => fail(s"$what: not a Shelley block: $other")
    def slot: BigInt = flat.header.slot
    def clock: PosixClock = clockOf(start, horizon, slot)

  /** The ledger state of `c` stamped with its block's number, as `MirrorRules` stamps it. */
  private def stamped(c: Case): LedgerState[E] =
    val ls = c.ticked.es.ls
    ls.copy[E](utxo =
      ls.utxo.copy[E](utxo = UtxoTables(ls.utxo.utxo.utxo.at(c.flat.header.blockNo.toLong)))
    )

  private def bbodyStateOf(c: Case): ShelleyBbodyState[E] =
    ShelleyBbodyState[E](stamped(c), c.ticked.bcur)

  private def envOf(c: Case): BbodyEnv[E] =
    BbodyEnv[E](pparamsOf(c.ticked.es.ls), c.ticked.es.chainAccount)

  /** The flat rules' environment of the block's transactions, as `EraBlock` makes it. */
  private def txEnvOf(c: Case, validation: TxEnv.Validation): TxEnv =
    val globals = c.globals
    val epoch = globals.epochOf(c.slot)
    TestLedger.env.copy(
      slot = c.slot,
      epoch = epoch,
      network = globals.networkId.wire,
      firstSlotNextEpoch = globals.firstSlot(epoch + 1),
      stabilityWindow = globals.stabilityWindow,
      txIndex = 0,
      updateQuorum = globals.quorum,
      clock = Some(c.clock),
      evaluator = ScarabEvaluator.default,
      decoder = ScarabEvaluator.defaultDecoder,
      validation = validation,
      referenceBuild = globals.ledger.referenceBuild
    )

  /** A flat failure in the form the suite compares ([[Compared]]). */
  protected enum Compared derives CanEqual:
    case Block(failure: BlockFailure)
    case Ledgers

    /** The era run stopped on the defect `cause` of the rules, where the flat rules refuse the
      * block for it, as the node reads either.
      */
    case Stopped(cause: xyz.kd5ujc.scarab.ledger.LedgerFailure)

  /** A failure as the recordings hold it: its compared form as text, with no space. */
  private def comparedCell(c: Compared): String = c match
    case Compared.Stopped(cause) =>
      "S" + FlatRecordings.digest(Bytes.fromArray(cause.toString.getBytes("UTF-8")))
    case other => other.toString.replace(" ", "")

  private def eraCompared(f: AlonzoBbodyPredFailure[E]): Compared = f match
    case AlonzoBbodyPredFailure.ShelleyInAlonzoBbodyPredFailure(s) =>
      s match
        case ShelleyBbodyPredFailure.WrongBlockBodySizeBBODY(_) |
            ShelleyBbodyPredFailure.InvalidBodyHashBBODY(_) =>
          Compared.Block(BlockFailure.BodyCommitment)
        case ShelleyBbodyPredFailure.LedgersFailure(_) => Compared.Ledgers
    case AlonzoBbodyPredFailure.TooManyExUnits(m) =>
      Compared.Block(BlockFailure.BlockExUnitsTooBig(m.supplied, m.expected))

  private def layoutOf(c: Case): StateLayout = c.layout

  /** The era run on `c`, every way, held to what the flat block path gave on it before it was
    * deleted (`fixtures/pre-conway-flat-blocks`, [[FlatBlockRecordings]]): serially and prepared,
    * to the same result; its verdict, state, blocks made and counters, and the era's BBODY itself
    * under each validation policy where the run reached a verdict, the recorded ones; the result of
    * the era run, its failures in the node's form.
    */
  private def judged(c: Case): Either[Vector[Compared], (LedgerState[E], BlocksMade, PlutusStats)] =
    val block = decodeBlock(c.raw, layoutOf(c))
    val Ran(serial, planned, _, _) =
      eraRun(c.globals, envOf(c), block, c.start, c.horizon, bbodyStateOf(c), c.clock.posix, None)
    assertEquals(planned, serial, s"${c.what}: the prepared plan")
    val p2 = phase2
    bodies
      .txSeqBlockBody(block.blockBody)
      .foreach { tx =>
        val fp = p2.footprint(tx)
        val body = p2.eraTx.body[TxLevel.Top](tx)(using p2.eraTx.bodyOf.top)
        assert(
          p2.eraTx.bodyOf
            .inputs[TxLevel.Top](body)(using p2.eraTx.bodyOf.top)
            .toSet
            .subsetOf(fp.reads),
          s"${c.what}: footprint"
        )
      }
    val era: Either[Vector[Compared], (LedgerState[E], BlocksMade, PlutusStats)] = serial match
      case Norm.Stopped(AlonzoRuleDefect.Ledger(cause: xyz.kd5ujc.scarab.ledger.LedgerFailure)) =>
        Left(Vector(Compared.Stopped(cause)))
      case Norm.Stopped(defect)    => fail(s"${c.what}: the era run's defect $defect")
      case Norm.Halted(fs, defect) => fail(s"${c.what}: the era run's defect $defect after $fs")
      case Norm.Refused(fs)        => Left(fs.map(eraCompared))
      case Norm.Applied(ls, made, plutus) =>
        Right((ls, made, plutus.getOrElse(fail(s"${c.what}: no counters"))))
    val stopped = era.left.exists(_.exists(_.isInstanceOf[Compared.Stopped]))
    // the era's BBODY under each policy, where the run reached a verdict
    val bbodyCells = policies.map { validation =>
      if stopped then "-"
      else
        val what = s"${c.what} ($validation)"
        val e = eraBbody(
          c.globals,
          envOf(c),
          block,
          contextOf(c.globals, c.start, c.horizon, validation, c.globals.ledger.referenceBuild),
          bbodyStateOf(c),
          txEnvOf(c, validation)
        )
        e match
          case Norm.Applied(ls, made, _) =>
            s"A:${FlatBlockRecordings.state(ls)}:${FlatBlockRecordings.made(made)}"
          case Norm.Refused(fs) =>
            assertEquals(Norm.Refused(fs), serial, s"$what: BBODY and the block run")
            s"R:${comparedCell(fs.map(eraCompared).last)}"
          case other => fail(s"$what: the era BBODY's $other")
    }
    // the reference reports the last recorded failure first: the flat rules' one failure was the
    // first the era run recorded, its last
    val nodeCell = era match
      case Right((ls, made, plutus)) =>
        s"A:${FlatBlockRecordings.state(ls)}:${FlatBlockRecordings.made(made)}:" +
          FlatBlockRecordings.plutus(plutus)
      case Left(fs) => s"R:${comparedCell(fs.last)}"
    recordedAs(s"${c.what} (${c.globals.ledger.referenceBuild})", nodeCell +: bbodyCells)
    era

  // ---- the recorded chains -----------------------------------------------------------------

  private def lines(path: Path): Vector[Bytes] =
    Files
      .readAllLines(path)
      .asScala
      .toVector
      .map(_.trim)
      .filter(_.nonEmpty)
      .map(l => ok(s"$path")(Bytes.fromHex(l)))

  /** The blocks of the era of `blocks`, the chain replayed from the genesis in `genesis` by the
    * node's rules, each with the state the node ticks it to under `build`.
    */
  private def recorded(genesis: Path, blocks: Path, build: ReferenceBuild): Vector[Case] =
    val setup = ok(s"$genesis")(NodeSetup.fromDirectory(ReferenceBuild.Release11_1)(genesis))
    val geometry = setup.geometry
    val globals = Globals(setup.globals.copy(referenceBuild = build), geometry)
    val horizon = BabbageRecorded.covering(globals)
    lines(blocks).zipWithIndex
      .foldLeft((setup.mirrorStart, Vector.empty[Case])) { case ((state, acc), (raw, i)) =>
        val what = s"$blocks block $i"
        val block = ok(what)(FlatBlock.decode(raw, geometry.byron.epochSlots))
        val next = ok(what)(MirrorSteps.block(setup, state, block.header, raw))
        block match
          case b: FlatBlock.Shelley if b.era == protocolEra =>
            (next, acc :+ ticked(what, setup, globals, state, b, raw, horizon))
          case _ => (next, acc)
      }
      ._2

  private def ticked(
      what: String,
      setup: NodeSetup,
      globals: Globals,
      before: MirrorState,
      block: FlatBlock.Shelley,
      raw: Bytes,
      horizon: Horizon
  ): Case =
    val transition = setup.praos.forks.transition(setup.geometry.k)
    val ctx = EraBlock.Context(
      globals,
      transition,
      MirrorStep.afterVotingOf(before)
    )
    val nes = MirrorStep.nesOf(before).getOrElse(fail(s"$what: no Shelley state"))
    val stampedNes = EraNes.mapUtxo(nes)(_.at(block.header.blockNo.toLong))
    ok(s"$what tick")(EraBlock.ticked(ctx)(stampedNes, block.header, block)) match
      case i: EraNes.InEra[e] =>
        NewEpochState
          .retype(i.era, sbe)(i.nes)
          .fold(fail(s"$what: ticked into ${i.era}"))(n =>
            Case(
              what,
              raw,
              n,
              globals,
              transition,
              globals.systemStart,
              horizon,
              before.ext.layout.stateLayout
            )
          )

  Vector("fixtures/eras", "fixtures/chain-dep").foreach { dir =>
    recordedTest(
      s"chain-$dir",
      s"$name's blocks of $dir: the era run gives the flat rules' verdict, state and counters"
    ) {
      builds.foreach { build =>
        val cases = recorded(Path.of(dir, "genesis"), Path.of(dir, "blocks.hex"), build)
        assertEquals(cases.size, counts(dir), s"$build: blocks of the era")
        val results = cases.map(judged)
        assert(results.forall(_.isRight), s"$build: every recorded block admitted")
        assertEquals(
          cases.map(_.flat.transactions.size).sum,
          counts(s"$dir transactions"),
          s"$build: transactions"
        )
      }
    }
  }

  // ---- the governance record's legacy proposals ----------------------------------------------

  /** The captures' blocks that propose an update, each on its ticked state with the node's record
    * holding proposals in the stored forms an earlier build left (#85, owner decision of 2026-11-30
    * on the plan's question 2): a field kept unread (key 17 holding text), a field in a form the
    * era's decoder refuses (key 20 as an indefinite list) proposed by as many delegates as the
    * quorum, and a key outside the era's update keys (15), in this epoch's proposals and the
    * next's. The era run, which reads the record through its glue, gives the flat rules' verdict,
    * state and counters: the proposals written back as they are stored, and the prediction voted
    * from them as the flat rule votes it.
    */
  private def hex(h: String): Bytes = ok(h)(Bytes.fromHex(h))

  /** A genesis key hash of none of the captures' delegates, whose proposal is injected. */
  private def delegate(i: Int): KeyHash[xyz.kd5ujc.scarab.ledger.state.Genesis] =
    ok("genesis key hash")(
      KeyHash.fromBytes[xyz.kd5ujc.scarab.ledger.state.Genesis](
        Bytes(Vector.fill[Byte](28)((0x60 + i).toByte))
      )
    )

  recordedTest(
    "legacy-proposals",
    s"$name: legacy stored proposals in the record, the era run gives the flat rules' verdict"
  ) {
    val unread = xyz.kd5ujc.scarab.ledger.ParamUpdate(Map(0 -> hex("01"), 17 -> hex("6161")))
    val indefinite =
      xyz.kd5ujc.scarab.ledger.ParamUpdate(Map(20 -> hex("9f1a000f42401a3b9aca00ff")))
    val outside = xyz.kd5ujc.scarab.ledger.ParamUpdate(Map(1 -> hex("01"), 15 -> hex("1863")))
    // a maximum header size past a `Word16`, which an earlier build's decoder admitted
    val wide = xyz.kd5ujc.scarab.ledger.ParamUpdate(Map(4 -> hex("1a00011170")))
    val proposing = Vector("fixtures/eras", "fixtures/chain-dep").flatMap { dir =>
      recorded(Path.of(dir, "genesis"), Path.of(dir, "blocks.hex"), ReferenceBuild.Release11_1)
        .filter(c => caseUpdates(c).nonEmpty)
    }
    assert(proposing.nonEmpty, "no recorded block proposes an update")
    proposing.foreach { c =>
      val quorum = c.globals.quorum.toBigInt.toInt
      val legacy = (Vector(unread, outside, wide) ++ Vector.fill(quorum)(indefinite)).zipWithIndex
        .map((u, i) => delegate(i) -> u)
      val injected = NewEpochState
        .es[E]
        .andThen(xyz.kd5ujc.scarab.ledger.state.EpochState.ls[E])
        .andThen(LedgerState.utxo[E])
        .andThen(ShelleyStateLenses.gov[E])
        .modify(g =>
          g.copy(
            curProposals = g.curProposals ++ legacy,
            futureProposals = g.futureProposals ++ legacy
          )
        )(
          c.ticked
        )
      val result = judged(c.copy(what = s"${c.what} with legacy proposals", ticked = injected))
      assert(result.isRight, s"${c.what}: $result")
    }
    // the quorum raised past the delegates', so that a quorum of injected proposals holding a key
    // outside the era (15) is the one winner: its update is adopted with the inert field, as the
    // flat rule adopts it, and the record written back is the flat rule's
    val raised = Word64.fromUnsigned(4L)
    val adopted = proposing.map { c =>
      val winning = Vector.fill(4)(
        xyz.kd5ujc.scarab.ledger.ParamUpdate(Map(0 -> hex("01"), 15 -> hex("1863")))
      ) :+ wide
      val injected = NewEpochState
        .es[E]
        .andThen(xyz.kd5ujc.scarab.ledger.state.EpochState.ls[E])
        .andThen(LedgerState.utxo[E])
        .andThen(ShelleyStateLenses.gov[E])
        .modify(g =>
          g.copy(curProposals =
            g.curProposals ++ winning.zipWithIndex.map((u, i) => delegate(i) -> u)
          )
        )(
          c.ticked
        )
      val quorate = c.globals.copy(ledger = c.globals.ledger.copy(updateQuorum = raised))
      judged(
        c.copy(what = s"${c.what} with a winning outside key", ticked = injected, globals = quorate)
      )
        .fold(fs => fail(s"${c.what}: refused $fs"), _._1)
    }
    assert(
      adopted.exists(ls =>
        ShelleyStateLenses.gov[E].get(ls.utxo).futurePParams.nextParams.exists(_.minUTxOValue == 99)
      ),
      "no recorded block voted the outside key's update"
    )
  }

  /** The captures' blocks that propose an update for their own epoch, before its point of no
    * return, each on its ticked state with the node's record already holding the block's own
    * proposals, so that its updates leave this epoch's proposals as they were, beside a quorum of
    * injected proposals holding a key outside the era's update keys (15), the quorum raised past
    * the delegates' so that theirs is the one winner, and no prediction. The reference votes on
    * every timely update however little it changes the proposals (`Shelley/Rules/Ppup.hs:180-192`,
    * cardano-ledger f649f975), as the flat rule does: the era run gives the flat rules' verdict,
    * state and counters, its record predicting the winner's fee and field (#85).
    */
  recordedTest(
    "timely-update",
    s"$name: a timely update that changes no proposal votes, the era run as the flat rules"
  ) {
    val winning = xyz.kd5ujc.scarab.ledger.ParamUpdate(Map(0 -> hex("01"), 15 -> hex("1863")))
    val raised = Word64.fromUnsigned(4L)
    val timely = Vector("fixtures/eras", "fixtures/chain-dep").flatMap { dir =>
      recorded(Path.of(dir, "genesis"), Path.of(dir, "blocks.hex"), ReferenceBuild.Release11_1)
        .flatMap { c =>
          val updates = caseUpdates(c).filter(_.epoch == c.globals.epochOf(c.slot))
          Option.when(updates.nonEmpty)(c -> updates)
        }
    }
    assert(timely.nonEmpty, "no recorded block proposes an update for its own epoch")
    val predicted = timely.map { (c, updates) =>
      val own = updates
        .flatMap(_.proposals.toVector)
        .map((k, u) =>
          ok("genesis key hash")(KeyHash.fromBytes[xyz.kd5ujc.scarab.ledger.state.Genesis](k)) -> u
        )
      val injected = NewEpochState
        .es[E]
        .andThen(xyz.kd5ujc.scarab.ledger.state.EpochState.ls[E])
        .andThen(LedgerState.utxo[E])
        .andThen(ShelleyStateLenses.gov[E])
        .modify(g =>
          g.copy(
            curProposals = g.curProposals ++ Vector
              .fill(4)(winning)
              .zipWithIndex
              .map((u, i) => delegate(i) -> u) ++ own,
            futureProposals = g.futureProposals,
            futurePParams =
              xyz.kd5ujc.scarab.ledger.state.FuturePParams.PotentialPParamsUpdate(None)
          )
        )(c.ticked)
      val quorate = c.globals.copy(ledger = c.globals.ledger.copy(updateQuorum = raised))
      val after = judged(
        c.copy(what = s"${c.what}, its proposals held before", ticked = injected, globals = quorate)
      ).fold(fs => fail(s"${c.what}: refused $fs"), _._1)
      assertEquals(
        ShelleyStateLenses.gov[E].get(after.utxo).curProposals,
        ShelleyStateLenses.gov[E].get(injected.es.ls.utxo).curProposals,
        s"${c.what}: the proposals as they were"
      )
      ShelleyStateLenses.gov[E].get(after.utxo).futurePParams
    }
    assert(
      predicted.exists(_.nextParams.exists(p => p.minFeeA == 1 && p.minUTxOValue == 99)),
      s"no timely update voted the outside key's update: $predicted"
    )
  }

  // ---- blocks as bytes -----------------------------------------------------------------------

  protected def node(raw: Bytes): Node = ok("cbor")(Cbor.decode(raw, Cbor.Limits.Unbounded))

  protected def items(n: Node): Vector[Node] = n.value match
    case Value.Arr(xs) => xs
    case other         => fail(s"not an array: $other")

  protected def array(parts: Vector[Bytes]): Bytes =
    val n = parts.size
    val head =
      if n < 24 then Bytes.fromArray(Array((0x80 + n).toByte))
      else if n < 256 then Bytes.fromArray(Array(0x98.toByte, n.toByte))
      else Bytes.fromArray(Array(0x99.toByte, (n >> 8).toByte, n.toByte))
    parts.foldLeft(head)(_ ++ _)

  protected def encoded(v: Value): Bytes = B.encode(B.leaf(v))

  /** The block `raw` with its body's four parts and its header body's fields as `body` and `header`
    * make them, every other item the bytes it was read as.
    */
  protected def crafted(raw: Bytes)(
      body: Vector[Bytes] => Vector[Bytes],
      header: (Vector[Bytes], Vector[Bytes]) => Vector[Bytes]
  ): Bytes =
    val outer = items(node(raw))
    val inner = items(outer(1))
    val signed = items(inner(0))
    val parts = body(inner.drop(1).map(_.original))
    val newHeader = array(
      Vector(array(header(items(signed(0)).map(_.original), parts)), signed(1).original)
    )
    array(Vector(outer(0).original, array(newHeader +: parts)))

  /** A header body's fields declaring the size and hash of the body `parts`: their bytes' length
    * and the digest of their digests (`hashAlonzoSegWits`).
    */
  protected def committing(fields: Vector[Bytes], parts: Vector[Bytes]): Vector[Bytes] =
    fields
      .updated(sizeField, encoded(Value.UInt(BigInt(parts.map(_.size).sum))))
      .updated(
        sizeField + 1,
        encoded(
          Value.ByteString(
            Blake2b.hash256.hash(Bytes(parts.flatMap(p => Blake2b.hash256.hash(p).value)))
          )
        )
      )

  /** The parts of a body of the one transaction `tx` (its body, witnesses, auxiliary data and
    * flag).
    */
  private def bodyOf(txs: Vector[FlatBlock.Transaction]): Vector[Bytes] =
    val aux = txs.zipWithIndex.collect { case (t, i) if t.auxiliaryData.nonEmpty => i }
    // a map of fewer than 24 entries, each index a small unsigned integer
    val auxMap = aux.foldLeft(Bytes.fromArray(Array((0xa0 + aux.size).toByte)))((m, i) =>
      m ++ encoded(Value.UInt(BigInt(i))) ++ txs(i).auxiliaryData.getOrElse(Bytes.empty)
    )
    Vector(
      array(txs.map(_.body)),
      array(txs.map(_.witnesses)),
      auxMap,
      array(txs.zipWithIndex.collect {
        case (t, i) if !t.isValid => encoded(Value.UInt(BigInt(i)))
      })
    )

  // ---- refusals crafted from a recorded block ----------------------------------------------

  private lazy val template: Case =
    recorded(
      Path.of("fixtures/eras", "genesis"),
      Path.of("fixtures/eras", "blocks.hex"),
      builds.head
    )
      .find(_.flat.transactions.nonEmpty)
      .getOrElse(fail("no recorded block of the era with a transaction"))

  private def craftedCase(what: String, base: Case = template)(
      header: (Vector[Bytes], Vector[Bytes]) => Vector[Bytes]
  ) =
    base.copy(what = what, raw = crafted(base.raw)(identity, header))

  /** `c` judged under the reference build `build`. */
  private def atBuild(c: Case, build: ReferenceBuild): Case =
    c.copy(
      what = s"${c.what} ($build)",
      globals = Globals(c.globals.ledger.copy(referenceBuild = build), c.globals.geometry)
    )

  recordedTest(
    "commitment",
    s"$name: another declared body hash, size or both, refused as the flat rules refuse it"
  ) {
    builds.foreach { build =>
      val base = atBuild(template, build)
      val otherHash = encoded(Value.ByteString(Bytes(Vector.fill(32)(7.toByte))))
      val hashed =
        craftedCase("another hash", base)((fs, _) => fs.updated(sizeField + 1, otherHash))
      val sized = craftedCase("another size", base)((fs, ps) =>
        fs.updated(sizeField, encoded(Value.UInt(BigInt(ps.map(_.size).sum + 1))))
      )
      val both = craftedCase("both", base)((fs, ps) =>
        fs.updated(sizeField, encoded(Value.UInt(BigInt(ps.map(_.size).sum + 1))))
          .updated(sizeField + 1, otherHash)
      )
      val commitment = Compared.Block(BlockFailure.BodyCommitment)
      assertEquals(judged(hashed), Left(Vector(commitment)))
      assertEquals(judged(sized), Left(Vector(commitment)))
      // both recorded, the size's first (`Alonzo/Rules/Bbody.hs:194-196`, cardano-ledger f649f975), then LEDGERS and the
      // units, which pass; the reference reports the last recorded first
      val Ran(serial, _, _, _) = eraRun(
        both.globals,
        envOf(both),
        decodeBlock(both.raw, layoutOf(both)),
        both.start,
        both.horizon,
        bbodyStateOf(both),
        both.clock.posix,
        None
      )
      serial match
        case Norm.Refused(
              Vector(
                AlonzoBbodyPredFailure.ShelleyInAlonzoBbodyPredFailure(
                  ShelleyBbodyPredFailure.InvalidBodyHashBBODY(hash)
                ),
                AlonzoBbodyPredFailure.ShelleyInAlonzoBbodyPredFailure(
                  ShelleyBbodyPredFailure.WrongBlockBodySizeBBODY(size)
                )
              )
            ) =>
          assertEquals(size.supplied, both.flat.bodySize)
          assertEquals(size.expected, both.flat.bodySize + 1)
          assertEquals(hash.expected.bytes, Bytes(Vector.fill(32)(7.toByte)))
          assertEquals(hash.supplied.bytes, both.flat.bodyHash)
        case other => fail(s"both: $other")
      assertEquals(judged(both), Left(Vector(commitment, commitment)))
    }
  }

  recordedTest(
    "envelope",
    s"$name: the header's protocol version and the body's size past the limit are the envelope's, not BBODY's"
  ) {
    val obsolete = craftedCase("major 12")((fs, _) => withMajor(fs, 12))
    // both BBODYs admit the block whatever its header's version
    assert(judged(obsolete).isRight, "major 12 through BBODY")
    val ls = template.ticked.es.ls
    val pp = ShelleyStateLenses.curPParams[E].get(ls.utxo)
    val header = obsolete.flat.header
    val setup = ok("setup")(
      NodeSetup.fromDirectory(ReferenceBuild.Release11_1)(Path.of("fixtures/eras", "genesis"))
    )
    def envelope(h: xyz.kd5ujc.scarab.ledger.Header.Shelley, maxBody: BigInt, ledgerMajor: BigInt) =
      setup.praos.forks.check(
        h.era,
        h.era,
        template.globals.epochOf(h.slot),
        h.protocolVersion._1,
        ledgerMajor,
        h.raw.size,
        pp.maxBlockHeaderSize,
        obsolete.flat.bodySize,
        maxBody,
        mainnet = false
      )
    assertEquals(header.protocolVersion._1, BigInt(12), "the header's major")
    assertEquals(envelope(header, pp.maxBlockBodySize, pp.protocolMajor), expectedEnvelope(pp))
    // the parameters' major past the node's: Praos's envelope refuses it, TPraos's reads the
    // header's
    assertEquals(
      envelope(template.flat.header, pp.maxBlockBodySize, BigInt(12)),
      expectedLedgerEnvelope
    )
    // the body past the parameters' limit: BBODY admits it, the envelope refuses it
    assertEquals(
      envelope(template.flat.header, BigInt(template.flat.bodySize - 1), pp.protocolMajor),
      Left(
        EnvelopeError.BlockSizeTooLarge(
          BigInt(template.flat.bodySize),
          BigInt(template.flat.bodySize - 1)
        )
      )
    )
  }

  // ---- blocks built of the accepted V1-context submissions ----------------------------------

  private def builtCase(
      what: String,
      nes: NewEpochState[E],
      globals: Globals,
      slot: BigInt,
      tx: FlatBlock.Transaction,
      clock: PosixClock,
      epochInfo: Horizon,
      more: Vector[FlatBlock.Transaction] = Vector.empty
  ): Case =
    // the case's clock as a system start and an era history, as the slice's suites read it
    val (start, horizon) = clock match
      case PosixClock.Forecast(s, h)                         => (s, h)
      case PosixClock.Extended(_, PosixClock.Forecast(s, h)) => (s, h)
      case other =>
        SystemStart(
          java.time.Instant.ofEpochMilli(ok("the system start")(other.posix(0)).toLong)
        ) ->
          epochInfo
    val block = crafted(template.raw)(
      _ => bodyOf(tx +: more),
      (fs, ps) => committing(fs.updated(1, encoded(Value.UInt(slot))), ps)
    )
    Case(what, block, nes, globals, _ => None, start, horizon, StateLayout.Node11_1)

  // a block of each V1-context submission the reference refused is refused, serially and
  // prepared, for the failure the reference's refusal names (`V1ContextSuite` holds Conway's blocks
  // of them, and every case's transaction): a run with no verdict, stopped by a defect, is not a
  // refusal, and fails here (CNF-2)
  test(
    s"$name: blocks of the refused V1-context submissions, refused as the reference refused them"
  ) {
    assert(refused.nonEmpty)
    refused.foreach { case ((w, n, g, s, t, cl, h), plutus, text) =>
      val c = builtCase(w, n, g, s, t, cl, h)
      val Ran(serial, planned, _, _) = eraRun(
        c.globals,
        envOf(c),
        decodeBlock(c.raw, layoutOf(c)),
        c.start,
        c.horizon,
        bbodyStateOf(c),
        c.clock.posix,
        None
      )
      (serial, planned) match
        case (Norm.Refused(fs), Norm.Refused(ps)) =>
          // a failing script's machine cause compares by identity: compared by its text
          assertEquals(ps.toString, fs.toString, s"${c.what}: the prepared plan")
          val utxos = fs.flatMap(utxosOf)
          assertEquals(utxos.size, fs.size, s"${c.what}: not UTXOS's alone: $fs")
          V1ContextRefusal.translation(plutus, text) match
            case Some(error) =>
              utxos match
                case Vector(AlonzoUtxosPredFailure.CollectErrors(es)) if es.tail.isEmpty =>
                  assertEquals(translationOf(es.head), Some(error), c.what)
                case other => fail(s"${c.what}: not the reference's translation refusal: $other")
            case None =>
              assert(V1ContextRefusal.mismatch(text), s"${c.what}: $text")
              utxos match
                case Vector(AlonzoUtxosPredFailure.ValidationTagMismatch(flag, _)) =>
                  assertEquals(flag == IsPhase2Valid.Phase2Valid, plutus.parts.isValid, c.what)
                case other => fail(s"${c.what}: not a validation tag mismatch: $other")
        case other => fail(s"${c.what}: refused both ways? (no verdict is incomplete) $other")
    }
  }

  // the overlay schedule at the era's boundary version: the stored decentralisation parameter one
  // (every slot an overlay slot), the era's `ppDG` reads it (Alonzo at 7) or is zero (Babbage at
  // 6), and the block is not or is counted for its issuer; with zero, counted at both
  test(s"$name: a block in an overlay slot of the stored d at version $overlayMajor") {
    // a recorded block of the era that proposes no update, which the version changed would refuse
    val base = recorded(
      Path.of("fixtures/eras", "genesis"),
      Path.of("fixtures/eras", "blocks.hex"),
      builds.head
    )
      .find(c => caseUpdates(c).isEmpty)
      .getOrElse(fail("no recorded block of the era without an update"))
    def counted(d: xyz.kd5ujc.scarab.codec.Rational): Boolean =
      val c = base.copy(
        what = s"d $d at $overlayMajor",
        ticked = withParams(base.ticked)(_.copy(d = d, protocolMajor = overlayMajor))
      )
      eraRun(
        c.globals,
        envOf(c),
        decodeBlock(c.raw, layoutOf(c)),
        c.start,
        c.horizon,
        bbodyStateOf(c),
        c.clock.posix,
        None
      ).serial match
        case Norm.Applied(_, made, _) =>
          val before = BlocksMade.iso.get(c.ticked.bcur).values.map(_.bits).sum
          val after = BlocksMade.iso.get(made).values.map(_.bits).sum
          assert(after == before || after == before + 1, s"${c.what}: $before -> $after")
          after == before + 1
        case other => fail(s"${c.what}: not admitted: $other")
    assertEquals(counted(xyz.kd5ujc.scarab.codec.Rational(1)), overlayCounted, "d one")
    assert(counted(xyz.kd5ujc.scarab.codec.Rational.zero), "d zero")
  }

  recordedTest(
    "v1-accepted",
    s"$name: blocks of the accepted V1-context submissions, their scripts run and counted"
  ) {
    val built = accepted.map((w, n, g, s, t, c, h) => builtCase(w, n, g, s, t, c, h))
    assert(built.nonEmpty)
    built.foreach { c =>
      val result = judged(c)
      val counters = result.fold(fs => fail(s"${c.what}: refused $fs"), _._3)
      assert(counters.scripts > 0, s"${c.what}: scripts counted $counters")
      // the transaction counted once, as its flag announced: passed, or failed and flagged invalid
      assertEquals(counters.succeeded + counters.failed, 1L, s"${c.what}: $counters")
      assertEquals(
        counters.failed == 1L,
        !c.flat.transactions.head.isValid,
        s"${c.what}: $counters"
      )
      // observed through the run's own clock, whatever translation its caller gives
      val observed =
        new java.util.concurrent.atomic.AtomicReference(Vector.empty[EraPhase2.Observation[E]])
      val Ran(serial, _, _, _) = eraRun(
        c.globals,
        envOf(c),
        decodeBlock(c.raw, layoutOf(c)),
        c.start,
        c.horizon,
        bbodyStateOf(c),
        _ =>
          Left(
            TranslationError.UnresolvedInput(
              xyz.kd5ujc.scarab.ledger.TxIn(Bytes(Vector.fill(32)(0.toByte)), 0)
            )
          ),
        Some(o => { val _ = observed.updateAndGet(_ :+ o); () })
      )
      assert(serial.isInstanceOf[Norm.Applied], s"${c.what}: $serial")
      // told once by the serial run and once by the plan, each the transaction's, its scripts' outcome
      // its flag's (a failure's term compares by identity, so the two are not compared whole)
      assertEquals(observed.get.size, 2, s"${c.what}: observations")
      assertEquals(
        observed.get.map(_.tx),
        Vector.fill(2)(observed.get.head.tx),
        s"${c.what}: observed"
      )
      assertEquals(
        observed.get.map(_.outcome.map {
          case xyz.kd5ujc.scarab.ledger.Phase2.Outcome.Passed(_)    => true
          case xyz.kd5ujc.scarab.ledger.Phase2.Outcome.Failed(_, _) => false
          case other                                                => fail(s"${c.what}: $other")
        }),
        Vector.fill(2)(Right(c.flat.transactions.head.isValid)),
        s"${c.what}: the observed outcomes"
      )
    }
  }

  // the contexts the node's speculator collects ahead of the rules (#1499): the era's LEDGERS takes
  // them, each script's request the very one collected, so no script is evaluated anew
  test(
    s"$name: blocks of the accepted V1-context submissions, the contexts collected ahead taken"
  ) {
    val built = accepted.map((w, n, g, s, t, c, h) => builtCase(w, n, g, s, t, c, h))
    assert(built.nonEmpty)
    built.foreach { c =>
      // the speculator reads the block apart from the rules, as the node does
      val block = decodeBlock(c.raw, layoutOf(c))
      val speculated = decodeBlock(c.raw, layoutOf(c))
      val stored = c.ticked.es.ls.utxo.utxo.utxo
      // planned as the speculator plans a queued block: its transactions with redeemers collected
      // from the outputs before it, none skipped
      val scripts = speculatedAhead(c.clock, c.ticked, c.flat, speculated)
        .getOrElse(fail(s"${c.what}: not speculated"))
      val collected = scripts.collect(stored.get)
      assertEquals(collected.skipped, 0, s"${c.what}: not collected")
      assertEquals(collected.collections.size, scripts.transactions, c.what)
      val kept = collected.collections.map(k =>
        contextsOf(k).getOrElse(fail(s"${c.what}: no contexts of the era"))
      )
      val underlying = ScarabEvaluator.default
      val results = kept.flatMap(_.scripts).map { pwc =>
        val request = PlutusWithContext.evalRequest(pwc)
        request -> underlying.evaluate(request)
      }
      assert(results.nonEmpty, s"${c.what}: no script collected")
      val calls = new java.util.concurrent.atomic.AtomicInteger()
      val looked = new java.util.concurrent.atomic.AtomicInteger()
      // a result found by the request itself, as the speculator's are (`Held.found`)
      val evaluator: ScriptEvaluator[cats.Id] = request =>
        results
          .collectFirst { case (r, result) if r eq request => result }
          .getOrElse { val _ = calls.incrementAndGet(); underlying.evaluate(request) }
      val ahead = new ContextsAhead[E]:
        def contexts(inputs: ContextInputs[E]): Option[KeptContexts[E]] =
          val _ = looked.incrementAndGet()
          kept.find(_.inputs.txId == inputs.txId)
      def run(evaluator: ScriptEvaluator[cats.Id], ahead: ContextsAhead[E]): Ran =
        eraRun(
          c.globals,
          envOf(c),
          block,
          c.start,
          c.horizon,
          bbodyStateOf(c),
          c.clock.posix(_),
          None,
          evaluator,
          ahead
        )
      val base = run(underlying, ContextsAhead.none[E])
      val taken = run(evaluator, ahead)
      assert(base.serial.isInstanceOf[Norm.Applied], s"${c.what}: ${base.serial}")
      assertEquals(taken.serial.toString, base.serial.toString, c.what)
      assertEquals(taken.planned.toString, base.planned.toString, c.what)
      assert(looked.get > 0, s"${c.what}: the rules did not look")
      assertEquals(calls.get, 0, s"${c.what}: scripts evaluated anew")
    }
  }

  // `--plutus-cases` (#85): a transaction the era run observes is written as the case the flat
  // rules' observation of it writes, byte for byte
  recordedTest(
    "case-files",
    s"$name: the case file of an observed transaction is the flat rules' observation's"
  ) {
    val built = accepted.map((w, n, g, s, t, c, h) => builtCase(w, n, g, s, t, c, h))
    assert(built.nonEmpty)
    built.foreach { c =>
      def written(record: xyz.kd5ujc.scarab.node.tools.PlutusCases => Unit): Map[String, String] =
        val dir = Files.createTempDirectory("plutus-cases")
        try
          val cases = xyz.kd5ujc.scarab.node.tools.PlutusCases(dir, 100, 100)
          record(cases)
          assertEquals(cases.failed(), Vector.empty, s"${c.what}: cases not written")
          Files
            .list(dir)
            .iterator
            .asScala
            .toVector
            .map(f => f.getFileName.toString -> Files.readString(f))
            .toMap
        finally
          Files.list(dir).iterator.asScala.foreach(Files.delete)
          Files.delete(dir)
      val era = written(cases =>
        val _ = eraRun(
          c.globals,
          envOf(c),
          decodeBlock(c.raw, layoutOf(c)),
          c.start,
          c.horizon,
          bbodyStateOf(c),
          c.clock.posix,
          Some(recordCase(cases))
        )
      )
      assertEquals(era.size, 1, s"${c.what}: era cases")
      // the case files the flat rules' observation wrote, recorded
      recordedAs(
        s"${c.what} case files",
        era.toVector
          .sortBy(_._1)
          .map((f, text) => s"$f:${FlatRecordings.digest(Bytes.fromArray(text.getBytes("UTF-8")))}")
      )
    }
  }

  test(
    s"$name: every recorded transaction's footprint matches its CBOR inputs, outputs and flag"
  ) {
    def readTxInSet(n: Node, what: String): SortedSet[TxIn] =
      val inner = n.value match
        case Value.Tag(t, content) if t == 258 => content.value
        case other                             => other
      inner match
        case Value.Arr(xs) =>
          SortedSet.from(xs.map(_.value match
            case Value.Arr(Vector(idNode, ixNode)) =>
              (idNode.value, ixNode.value) match
                case (Value.ByteString(id), Value.UInt(ix)) => TxIn(id, ix)
                case other => fail(s"$what: unexpected TxIn item: $other")
            case other => fail(s"$what: unexpected TxIn: $other")))
        case other => fail(s"$what: unexpected TxIn set: $other")
    def expectedFootprint(what: String, raw: Bytes, valid: Boolean): TxDependencies.Footprint =
      val fields = Cbor.decode(raw, Cbor.Limits.Unbounded).toOption.map(_.value) match
        case Some(Value.Map(kvs)) =>
          kvs.flatMap { (k, v) =>
            k.value match
              case Value.UInt(key) if key.isValidInt => Some(key.toInt -> v)
              case _                                 => None
          }.toMap
        case other => fail(s"$what: body is not a CBOR map: $other")
      val txId = Blake2b.hash256.hash(raw)
      val inputs = fields.get(0).fold(SortedSet.empty[TxIn])(readTxInSet(_, s"$what inputs"))
      val outputsCount = fields
        .get(1)
        .map(_.value match
          case Value.Arr(xs) => xs.size
          case other         => fail(s"$what: outputs is not an array: $other"))
        .getOrElse(0)
      val collateral =
        fields.get(13).fold(SortedSet.empty[TxIn])(readTxInSet(_, s"$what collateral"))
      val referenceInputs =
        fields.get(18).fold(SortedSet.empty[TxIn])(readTxInSet(_, s"$what reference"))
      val hasCollateralReturn = fields.contains(16)
      val reads = (inputs ++ collateral ++ referenceInputs).toSet
      val consumes = (if valid then inputs else collateral).toSet
      val creates =
        if valid then Vector.tabulate(outputsCount)(i => TxIn(txId, BigInt(i)))
        else if hasCollateralReturn then Vector(TxIn(txId, BigInt(outputsCount)))
        else Vector.empty
      TxDependencies.Footprint(reads, consumes, creates)

    val txs = recordedTxs
    assert(txs.nonEmpty)
    val p2 = phase2
    txs.foreach { (what, tx) =>
      val valid = p2.eraTx.isValid(tx) == IsPhase2Valid.Phase2Valid
      assertEquals(p2.footprint(tx), expectedFootprint(what, bodyBytes(tx), valid), what)
    }
    assertEquals(hasRefInputsInRecorded, hasReferenceInputs, "reference inputs")
    val returning = returningCollateralParts
    assertEquals(returning.nonEmpty, hasReferenceInputs, "a collateral return")
    returning.foreach { (what, parts) =>
      val footprint = p2.footprint(decodeTx(parts.copy(isValid = false)))
      val expected = expectedFootprint(s"$what flagged invalid", parts.body, valid = false)
      assertEquals(footprint, expected, s"$what flagged invalid")
      assert(footprint.creates.nonEmpty, s"$what flagged invalid: its collateral return")
    }
  }

  /** A transaction of the era read from a block's parts. */
  protected def decodeTx(t: FlatBlock.Transaction): Tx[TxLevel.Top, E]

  /** Whether the era's transactions have reference inputs and a collateral return. */
  protected def hasReferenceInputs: Boolean

  /** The node's case recorder told of an observation of the era's run (`--plutus-cases`). */
  protected def recordCase(cases: xyz.kd5ujc.scarab.node.tools.PlutusCases)(
      o: EraPhase2.Observation[E]
  ): Unit

  recordedTest(
    "two-scripts",
    s"$name: a block of two script transactions, prepared: its batches, observations, counters and state the serial run's"
  ) {
    // the first two accepted submissions flagged valid, on the first's state with the second's
    // outputs added: their inputs are disjoint, so the plan runs their scripts in one batch
    val valid = accepted.filter(_._5.isValid)
    val (what, nes, globals, slot, tx, clock, epochInfo) = valid(0)
    val (_, other, _, _, second, _, _) = valid(1)
    val both = NewEpochState
      .es[E]
      .andThen(xyz.kd5ujc.scarab.ledger.state.EpochState.ls[E])
      .andThen(LedgerState.utxo[E])
      .modify(u => u.copy[E](utxo = UtxoTables(u.utxo.utxo ++ other.es.ls.utxo.utxo.utxo.toMap)))(
        nes
      )
    val c = builtCase(
      s"$what and ${valid(1)._1}",
      both,
      globals,
      slot,
      tx,
      clock,
      epochInfo,
      Vector(second)
    )
    val counters = judged(c).fold(fs => fail(s"${c.what}: refused $fs"), _._3)
    assertEquals((counters.succeeded, counters.failed), (2L, 0L), s"${c.what}: $counters")
    val observed =
      new java.util.concurrent.atomic.AtomicReference(Vector.empty[EraPhase2.Observation[E]])
    val ran = eraRun(
      c.globals,
      envOf(c),
      decodeBlock(c.raw, layoutOf(c)),
      c.start,
      c.horizon,
      bbodyStateOf(c),
      c.clock.posix,
      Some(o => { val _ = observed.updateAndGet(_ :+ o); () })
    )
    assert(ran.preparable, c.what)
    assertEquals(ran.batches, Vector(Vector(0, 1)), s"${c.what}: batches")
    assertEquals(ran.planned, ran.serial, s"${c.what}: the plan")
    // the plan's observations (`eraRun` resolves the plan before the serial run), then the serial
    // run's, each of the two transactions in order
    val txIds = bodies.txSeqBlockBody(decodeBlock(c.raw, layoutOf(c)).blockBody).map(phase2.txId)
    assertEquals(observed.get.map(o => phase2.txId(o.tx)), txIds ++ txIds, s"${c.what}: observed")
  }

  // ---- a block of two script transactions, the later spending what the earlier makes --------

  /** What the later of two script transactions of a built block spends of the earlier one's. */
  protected enum Dependence:
    /** The earlier one's first output, locked by the later one's script: both flagged valid. */
    case Output

    /** The earlier one's collateral return (Babbage's `collOuts`, `Babbage/Collateral.hs:43-60`,
      * entered by UTXO for a transaction flagged invalid, `Babbage/Rules/Utxo.hs:474-488`,
      * cardano-ledger f649f975): the earlier one flagged invalid, its script failing, the later one
      * spending the return and a script's output.
      */
    case CollateralReturn

  /** What the era's later transactions may spend of an earlier one's: an output in every era, the
    * collateral return from Babbage, which has one.
    */
  protected def dependences: Vector[Dependence]

  /** `encodeLangViews` of PlutusV1's view of the parameters of `ls` (`Alonzo/PParams.hs:566-597`,
    * cardano-ledger f649f975): the last part of a V1 script transaction's integrity hash.
    */
  protected def v1Views(ls: LedgerState[E]): Bytes

  /** A built block's two script transactions (`txs`) and the state they are judged on (`nes`, the
    * network's rules, the slot and the clock), with the input the later spends of what the earlier
    * makes (`spent`) and that input as the later's PlutusV1 context must hold it (`resolved`, a
    * `TxInInfo` as `Data`).
    */
  private final case class Dependent(
      nes: NewEpochState[E],
      globals: Globals,
      slot: BigInt,
      clock: PosixClock,
      epochInfo: Horizon,
      txs: Vector[FlatBlock.Transaction],
      spent: xyz.kd5ujc.scarab.ledger.TxIn,
      resolved: PlutusData
  )

  /** Two script transactions built in the era's forms (untagged sets, array-form redeemers, the
    * script integrity hash over the era's language views), signed by a key of the test's own, on
    * the state of the first accepted V1-context submission (its parameters, the reference's V1 cost
    * model among them) holding only the outputs they spend.
    */
  private def dependent(dependence: Dependence): Dependent =
    import xyz.kd5ujc.scarab.ledger.era.conway.ConwayImp
    import xyz.kd5ujc.scarab.plutus.PlutusLanguage
    val (_, nes, globals, slot, _, clock, epochInfo) =
      accepted.find(_._5.isValid).getOrElse(fail("no accepted submission flagged valid"))
    val succeeds =
      ConwayImp.example(ConwayImp.Example.AlwaysSucceedsWithDatum, PlutusLanguage.V1)
    val fails = ConwayImp.example(ConwayImp.Example.AlwaysFailsWithDatum, PlutusLanguage.V1)
    Vector(succeeds, fails).foreach(s =>
      assertEquals(B.scriptHash(ConwayImp.tagOf(PlutusLanguage.V1), s.script), s.hash, "a V1 hash")
    )
    // the scripts' `PlutusArgs` (`Alonzo/ImpTest.hs:391-417`, cardano-ledger f649f975)
    val (redeemerArg, datumArg) = ConwayImp.argsOf(ConwayImp.Example.AlwaysSucceedsWithDatum)
    val datum = B.uint(datumArg.getOrElse(fail("a spending script's datum")))
    val redeemer = B.uint(redeemerArg)
    // a key of its own, the same on every run: the state after the block is recorded
    val key = TestLedger.key(0x5c.toByte)
    val views = v1Views(nes.es.ls)
    val ada = BigInt(1000000)
    val fee = ada
    def locked(script: ConwayImp.Binary, coin: BigInt): Node =
      B.datumHashOut(B.scriptAddress(script.hash), coin * ada, B.dataHash(datum))
    def paid(coin: BigInt): Node = B.out(B.keyAddress(key), coin * ada)

    /** The PlutusV1 `TxInInfo` of the input `in` resolved to an output of `coin` ada at the
      * credential `credential`, with no staking credential and the datum hash `datumHash`, each as
      * its `ToData` makes it: constructor 0 of the reference and the output (`V1/Contexts.hs:74-77,
      * 304`), of the transaction's id (constructor 0) and the index, of the address, value and
      * `Maybe` datum hash (`V1/Tx.hs:95-117,169-171`); the address of the credential and `Maybe`
      * staking credential (`V1/Address.hs:87`), `Just` constructor 0 and `Nothing` 1
      * (`PlutusTx/IsData/Instances.hs:24`), a value the map of the ada symbol to the ada token's
      * quantity (`V1/Value.hs:275-278`), each hash its bytes (plutus 261766ad).
      */
    def inInfo(
        in: xyz.kd5ujc.scarab.ledger.TxIn,
        credential: PlutusData,
        coin: BigInt,
        datumHash: Option[Bytes]
    ): PlutusData =
      def constr(tag: Int, fields: PlutusData*) = PlutusData.Constr(BigInt(tag), fields.toVector)
      val empty = PlutusData.B(Bytes.empty)
      constr(
        0,
        constr(0, constr(0, PlutusData.B(in.id)), PlutusData.I(in.index)),
        constr(
          0,
          constr(0, credential, constr(1)),
          PlutusData.Map(
            Vector(empty -> PlutusData.Map(Vector(empty -> PlutusData.I(coin * ada))))
          ),
          datumHash.fold(constr(1))(h => constr(0, PlutusData.B(h)))
        )
      )

    /** A transaction spending `inputs` (in their order, the script's at `scriptIx`) by `script`,
      * paying `outputs` and the fee, its collateral `collateral` (and its return), signed by `key`.
      */
    def spending(
        inputs: Vector[B.In],
        scriptIx: Int,
        script: ConwayImp.Binary,
        outputs: Vector[Node],
        collateral: B.In,
        collateralReturn: Option[Node],
        valid: Boolean
    ): FlatBlock.Transaction =
      // `[tag, index, data, ex_units]`: a spending redeemer, its units within the transaction's
      val redeemers =
        B.arr(B.arr(B.uint(0), B.uint(scriptIx), redeemer, B.arr(B.uint(ada), B.uint(1000 * ada))))
      val dats = B.arr(datum)
      // the redeemers' bytes, the datums' and the language views (`Alonzo/Tx.hs:391-395`,
      // cardano-ledger f649f975)
      val integrity = Blake2b.hash256.hash(B.encode(redeemers) ++ B.encode(dats) ++ views)
      val fields = Vector(
        0 -> B.arr(inputs.map(_.node)*),
        1 -> B.arr(outputs*),
        2 -> B.uint(fee),
        11 -> B.bytes(integrity),
        13 -> B.arr(collateral.node)
      ) ++ collateralReturn.map(16 -> _)
      val body = B.body(fields*)
      val wits = B.cmap(
        B.uint(0) -> B.arr(B.arr(B.bytes(key.vkey), B.bytes(key.sign(B.id(body))))),
        B.uint(3) -> B.arr(B.bytes(script.script)),
        B.uint(4) -> dats,
        B.uint(5) -> redeemers
      )
      FlatBlock.Transaction(B.encode(body), B.encode(wits), None, valid)

    // the script's output the later transaction spends besides: of the id of 32 zero bytes, first
    // among any inputs, so that its redeemer's index is 0 whatever the earlier one's id
    val zero = B.In(Bytes(Vector.fill(32)(0.toByte)))
    val (failing, collateralA, collateralB) = (B.fresh(1), B.fresh(2), B.fresh(3))
    val (funds, txs, spent, resolved) = dependence match
      case Dependence.Output =>
        val a = spending(
          Vector(zero),
          0,
          succeeds,
          Vector(locked(succeeds, 9)),
          collateralA,
          None,
          valid = true
        )
        val b = spending(
          Vector(B.In(a.id, 0)),
          0,
          succeeds,
          Vector(paid(8)),
          collateralB,
          None,
          valid = true
        )
        val made = xyz.kd5ujc.scarab.ledger.TxIn(a.id, 0)
        (
          Vector(zero -> locked(succeeds, 10), collateralA -> paid(5), collateralB -> paid(5)),
          Vector(a, b),
          made,
          // `ScriptCredential`, constructor 1 (`V1/Credential.hs:75`, plutus 261766ad)
          inInfo(
            made,
            PlutusData.Constr(BigInt(1), Vector(PlutusData.B(succeeds.hash))),
            9,
            Some(B.dataHash(datum))
          )
        )
      case Dependence.CollateralReturn =>
        // five ada of collateral, three returned: two kept, past 150% of the fee
        val a = spending(
          Vector(failing),
          0,
          fails,
          Vector(paid(9)),
          collateralA,
          Some(paid(3)),
          valid = false
        )
        // the return's place is the number of the earlier one's outputs (`mkCollateralTxIn`)
        val returned = xyz.kd5ujc.scarab.ledger.TxIn(a.id, 1)
        val b = spending(
          Vector(zero, B.In(a.id, 1)),
          0,
          succeeds,
          Vector(paid(12)),
          collateralB,
          None,
          valid = true
        )
        (
          Vector(
            zero -> locked(succeeds, 10),
            failing -> locked(fails, 10),
            collateralA -> paid(5),
            collateralB -> paid(5)
          ),
          Vector(a, b),
          returned,
          // `PubKeyCredential`, constructor 0 (`V1/Credential.hs:75`, plutus 261766ad)
          inInfo(returned, PlutusData.Constr(BigInt(0), Vector(PlutusData.B(key.hash))), 3, None)
        )
    given xyz.kd5ujc.scarab.ledger.ByteStrings =
      xyz.kd5ujc.scarab.ledger.ByteStrings
        .of(xyz.kd5ujc.scarab.ledger.DecoderVersion.of(protocolEra))
    val utxo = funds.map((in, out) =>
      xyz.kd5ujc.scarab.ledger.TxIn(in.txId, BigInt(in.ix)) ->
        ok("a funded output")(xyz.kd5ujc.scarab.ledger.TxOut.fromBytes(B.encode(out)))
    )
    Dependent(Build.funded(nes, utxo.toMap), globals, slot, clock, epochInfo, txs, spent, resolved)

  recordedTest(
    "dependent-scripts",
    s"$name: a block of two script transactions, the later spending what the earlier makes, prepared in two batches as the serial run goes"
  ) {
    dependences.foreach { dependence =>
      builds.foreach { build =>
        val d = dependent(dependence)
        val txs = d.txs
        val c = atBuild(
          builtCase(
            s"the later spending the earlier's $dependence",
            d.nes,
            d.globals,
            d.slot,
            txs(0),
            d.clock,
            d.epochInfo,
            txs.drop(1)
          ),
          build
        )
        val (earlier, later, spent) = (txs(0).id, txs(1).id, d.spent)
        assertEquals(spent.id, earlier, s"${c.what}: the earlier's")
        // the later transaction reads what the earlier one makes, in the era's footprints as in the
        // flat ones (`judged` holds the two equal)
        val block = decodeBlock(c.raw, layoutOf(c))
        val typed = bodies.txSeqBlockBody(block.blockBody)
        assert(phase2.footprint(typed(0)).creates.contains(spent), s"${c.what}: made")
        assert(phase2.footprint(typed(1)).reads.contains(spent), s"${c.what}: read")
        // both ways the same, and the earlier one's output spent by the later
        val (ls, _, counters) = judged(c).fold(fs => fail(s"${c.what}: refused $fs"), identity)
        val expected = dependence match
          case Dependence.Output           => (2L, 0L)
          case Dependence.CollateralReturn => (1L, 1L)
        assertEquals((counters.succeeded, counters.failed), expected, s"${c.what}: $counters")
        val held = ls.utxo.utxo.utxo.toMap.keySet
        assert(!held.contains(spent), s"${c.what}: the earlier one's output left")
        assert(held.contains(xyz.kd5ujc.scarab.ledger.TxIn(later, 0)), s"${c.what}: the later's")
        val observed =
          new java.util.concurrent.atomic.AtomicReference(Vector.empty[EraPhase2.Observation[E]])
        // every request the run's evaluator is asked, in order
        val requests = new java.util.concurrent.atomic.AtomicReference(Vector.empty[EvalRequest])
        val recording: ScriptEvaluator[cats.Id] = request =>
          val _ = requests.updateAndGet(_ :+ request)
          ScarabEvaluator.default.evaluate(request)
        val ran = eraRun(
          c.globals,
          envOf(c),
          block,
          c.start,
          c.horizon,
          bbodyStateOf(c),
          c.clock.posix,
          Some(o => { val _ = observed.updateAndGet(_ :+ o); () }),
          recording
        )
        // the later one's scripts in a batch after the earlier one's: its job at the level past
        // its parent's (`TxDependencies.levelsOf`)
        assert(ran.preparable, c.what)
        assertEquals(ran.batches, Vector(Vector(0), Vector(1)), s"${c.what}: batches")
        assertEquals(ran.planned, ran.serial, s"${c.what}: the plan")
        assert(ran.serial.isInstanceOf[Norm.Applied], s"${c.what}: ${ran.serial}")
        // the fields of a V1 spending script's `TxInfo`: its context, the last argument, is
        // constructor 0 of the `TxInfo` and the purpose, the `TxInfo` constructor 0 of its ten
        // fields, the inputs first and the transaction's id last (`V1/Contexts.hs:100-121,305,314`,
        // plutus 261766ad)
        def txInfo(r: EvalRequest): Vector[PlutusData] = r.args.lastOption match
          case Some(PlutusData.Constr(_, Vector(PlutusData.Constr(_, fields), _)))
              if fields.sizeIs == 10 =>
            fields
          case other => fail(s"${c.what}: not a V1 spending context: $other")
        def txId(id: Bytes): PlutusData = PlutusData.Constr(BigInt(0), Vector(PlutusData.B(id)))
        // the plan's jobs run first, last batch first (the later's, then the earlier's), then the
        // serial run's scripts in order: the later's requests the first and the last
        val asked = requests.get
        assertEquals(
          asked.map(txInfo(_)(9)),
          Vector(later, earlier, earlier, later).map(txId),
          s"${c.what}: the requests' transactions"
        )
        val ref = PlutusData.Constr(BigInt(0), Vector(txId(spent.id), PlutusData.I(spent.index)))
        Vector("the plan" -> asked(0), "the serial run" -> asked(3)).foreach { (by, request) =>
          val inputs = txInfo(request)(0) match
            case PlutusData.List(items) => items
            case other                  => fail(s"${c.what}: ${by}'s inputs $other")
          // the input the later spends of the earlier's, resolved to the output the earlier made
          assertEquals(
            inputs.filter {
              case PlutusData.Constr(_, Vector(r, _)) => r == ref
              case _                                  => false
            },
            Vector(d.resolved),
            s"${c.what}: ${by}'s context of the earlier's output"
          )
        }
        assertEquals(
          asked(0),
          asked(3),
          s"${c.what}: the later's request, the plan's and the serial run's"
        )
        // the plan's observations (`eraRun` resolves the plan before the serial run), then the
        // serial run's, each of the two in order: the same but for their outcomes (a failure's term
        // compares by identity), each outcome its transaction's flag
        val txIds = typed.map(phase2.txId)
        assertEquals(
          observed.get.map(o => phase2.txId(o.tx)),
          txIds ++ txIds,
          s"${c.what}: observed"
        )
        val (byPlan, bySerial) = observed.get
          .map(o => (phase2.txId(o.tx), o.params, o.slot, o.spent, o.references, o.clock))
          .splitAt(2)
        assertEquals(byPlan, bySerial, s"${c.what}: the plan's observations")
        assert(bySerial(1)._4.contains(spent), s"${c.what}: the later's observed input")
        assertEquals(
          observed.get.map(_.outcome.map {
            case xyz.kd5ujc.scarab.ledger.Phase2.Outcome.Passed(_)    => true
            case xyz.kd5ujc.scarab.ledger.Phase2.Outcome.Failed(_, _) => false
            case other                                                => fail(s"${c.what}: $other")
          }),
          Vector.fill(2)(txs.map(t => Right(t.isValid))).flatten,
          s"${c.what}: the observed outcomes"
        )
      }
    }
  }

  recordedTest(
    "missing-inputs",
    s"$name: a built block whose inputs the state does not hold, refused by LEDGERS both ways"
  ) {
    val (what, nes, globals, slot, tx, clock, epochInfo) = accepted.head
    val empty = NewEpochState
      .es[E]
      .andThen(xyz.kd5ujc.scarab.ledger.state.EpochState.ls[E])
      .andThen(LedgerState.utxo[E])
      .modify(u => u.copy[E](utxo = UtxoTables(xyz.kd5ujc.scarab.ledger.Utxo.empty)))(nes)
    builds.foreach { build =>
      val g = Globals(globals.ledger.copy(referenceBuild = build), globals.geometry)
      val c = builtCase(s"$what, its inputs spent ($build)", empty, g, slot, tx, clock, epochInfo)
      // the era run records each failure of its LEDGER (the inputs, the collateral, the balance),
      // the flat rules stop at the first
      judged(c) match
        case Left(fs) =>
          assert(fs.sizeIs > 1, s"${c.what}: $fs")
          assertEquals(fs.distinct, Vector(Compared.Ledgers), c.what)
        case other => fail(s"${c.what}: $other")
      // whole and in order: the era LEDGERS's own failures, each embedded in BBODY
      val Ran(serial, _, _, _) = eraRun(
        c.globals,
        envOf(c),
        decodeBlock(c.raw, layoutOf(c)),
        c.start,
        c.horizon,
        bbodyStateOf(c),
        c.clock.posix,
        None
      )
      val ls = stamped(c)
      val ledgers = eraLedgersInBbody(
        c.globals,
        rules.LedgersEnv[E](
          c.slot,
          ok("epoch")(xyz.kd5ujc.scarab.ledger.state.EpochNo.fromBigInt(c.globals.epochOf(c.slot))),
          pparamsOf(ls),
          c.ticked.es.chainAccount
        ),
        ls,
        decodeBlock(c.raw, layoutOf(c)),
        contextOf(c.globals, c.start, c.horizon, TxEnv.Validation.All, build),
        txEnvOf(c, TxEnv.Validation.All)
      )
      assert(ledgers.nonEmpty, c.what)
      assertEquals(serial, Norm.Refused(ledgers), s"${c.what}: LEDGERS's failures, embedded")
    }
  }

  /** The era's LEDGERS on the block's transactions from `ls`, one level below the root as BBODY
    * runs it, its failures in the reference's order, each embedded in BBODY (`Embed ledgers (BBODY
    * era)`).
    */
  protected def eraLedgersInBbody(
      globals: Globals,
      env: rules.LedgersEnv[E],
      ls: LedgerState[E],
      block: Block[H, E],
      context: UtxoContext[E],
      ctx: TxEnv
  ): Vector[AlonzoBbodyPredFailure[E]]

  recordedTest(
    "horizon",
    s"$name: blocks of the forecast-horizon cases, the run's scripts' slots translated as its LEDGERS annotates them"
  ) {
    val built = horizonCases.map((w, n, g, s, t, c, h) => builtCase(w, n, g, s, t, c, h))
    assert(built.nonEmpty)
    val verdicts = built.map { c =>
      val result = judged(c)
      // what the run observes does not read its caller's translation: told by the serial run and
      // the plan for a transaction whose scripts ran, none for one refused before they ran
      val observed =
        new java.util.concurrent.atomic.AtomicReference(Vector.empty[EraPhase2.Observation[E]])
      val Ran(serial, _, _, _) = eraRun(
        c.globals,
        envOf(c),
        decodeBlock(c.raw, layoutOf(c)),
        c.start,
        c.horizon,
        bbodyStateOf(c),
        _ => Left(TranslationError.RedeemerPointerPointsToNothing(0, 0)),
        Some(o => { val _ = observed.updateAndGet(_ :+ o); () })
      )
      val told = serial match
        case Norm.Applied(_, _, plutus) =>
          assertEquals(
            observed.get.size,
            2 * plutus.fold(0L)(p => p.succeeded + p.failed).toInt,
            c.what
          )
          observed.get.size
        case Norm.Refused(_) | Norm.Stopped(_) | Norm.Halted(_, _) => 0
      (c.what, result.isRight, told)
    }
    assertEquals(verdicts.count(_._2), horizonAccepted, s"accepted: $verdicts")
    assert(verdicts.map(_._3).sum > 0, s"observed: $verdicts")
  }

  /** How many of the forecast-horizon cases the reference accepted. */
  protected def horizonAccepted: Int

  /** `nes` with its parameters in force changed by `f`. */
  private def withParams(nes: NewEpochState[E])(f: ProtocolParams => ProtocolParams) =
    NewEpochState
      .es[E]
      .andThen(xyz.kd5ujc.scarab.ledger.state.EpochState.ls[E])
      .andThen(LedgerState.utxo[E])
      .andThen(ShelleyStateLenses.curPParams[E])
      .modify(f)(nes)

  recordedTest(
    "units",
    s"$name: a built block's units past maxBlockExUnits, refused as the flat rules refuse it"
  ) {
    builds.foreach { build =>
      val (what, nes, globals, slot, tx, clock, epochInfo) = accepted.head
      val lowered = withParams(nes)(_.copy(maxBlockExUnits = ExUnits(1, 1)))
      val c = atBuild(
        builtCase(s"$what, units past 1/1", lowered, globals, slot, tx, clock, epochInfo),
        build
      )
      judged(c) match
        case Left(Vector(Compared.Block(BlockFailure.BlockExUnitsTooBig(used, max)))) =>
          assertEquals(max, ExUnits(1, 1))
          assert(!used.fits(max))
        case other => fail(s"$what: $other")
      // and another declared hash: both recorded, the hash's first, so reported last, as the flat
      // rules' one failure
      val rehashed = c.copy(
        what = s"$what, units past 1/1 and another hash",
        raw = crafted(c.raw)(
          identity,
          (fs, _) =>
            fs.updated(sizeField + 1, encoded(Value.ByteString(Bytes(Vector.fill(32)(7.toByte)))))
        )
      )
      judged(rehashed) match
        case Left(
              Vector(
                Compared.Block(BlockFailure.BlockExUnitsTooBig(_, max)),
                Compared.Block(BlockFailure.BodyCommitment)
              )
            ) =>
          assertEquals(max, ExUnits(1, 1))
        case other => fail(s"$what: $other")
    }
  }

  recordedTest(
    "body-size",
    s"$name: a body past maxBlockBodySize, admitted by both BBODYs (the envelope's check)"
  ) {
    val small = template.copy(
      what = "maxBlockBodySize below the body",
      ticked =
        withParams(template.ticked)(_.copy(maxBlockBodySize = BigInt(template.flat.bodySize - 1)))
    )
    assert(judged(small).isRight)
  }

  // ---- Preview from Origin -------------------------------------------------------------------

  preview.foreach { file =>
    recordedTest(
      s"preview-$file",
      s"$name: Preview's $file from genesis, the era run gives the flat rules' verdict and state"
    ) {
      builds.foreach { build =>
        val genesis = Path.of("fixtures/preview/genesis")
        val blocks = Path.of("fixtures/preview", file)
        val cases = recorded(genesis, blocks, build)
        assertEquals(cases.size, counts(file), s"$build: blocks judged")
        // under 11.2, whose state layout is not implemented yet (the node's setup refuses the
        // build before any rule runs), the block with a pool's registration stops both ways
        val stopped =
          cases.map(judged).collect { case Left(Vector(Compared.Stopped(cause))) => cause }
        assertEquals(stopped.size, counts(s"$file stopped $build"), s"$build: stopped")
        assert(stopped.forall(_.isInstanceOf[xyz.kd5ujc.scarab.ledger.LedgerFailure.LayoutNotYet]))
        assertEquals(
          cases.map(_.flat.transactions.size).sum,
          counts(s"$file transactions"),
          s"$build: transactions"
        )
      }
    }
  }

/** The harness of an era's BBODY run directly ([[PreConwayBbodySuite.eraBbody]]): the BBODY state,
  * the governance state UTXO's PPUP changes and the events told, in one judgment.
  */
final class BbodyRun[E <: EraTag]:
  type S = (ShelleyBbodyState[E], ShelleyGovState[E], Chain[BbodyEvent[E]])
  type F[A] = RuleT[BbodyPredFailure[E], Defect, S, A]
  import RuleT.given

  given Stateful[F, ShelleyBbodyState[E]] =
    summon[Stateful[F, S]].focus(Lens[S, ShelleyBbodyState[E]](_._1)(b => s => (b, s._2, s._3)))
  given Stateful[F, ShelleyGovState[E]] =
    summon[Stateful[F, S]].focus(Lens[S, ShelleyGovState[E]](_._2)(g => s => (s._1, g, s._3)))
  given Tell[F, Chain[BbodyEvent[E]]] = new Tell[F, Chain[BbodyEvent[E]]]:
    val functor: cats.Functor[F] = summon[cats.Monad[F]]
    def tell(l: Chain[BbodyEvent[E]]): F[Unit] =
      summon[Stateful[F, S]].modify((b, g, e) => (b, g, e ++ l))
  given Raise[F, ScriptVerdictUnavailable] =
    summon[Raise[F, Defect]].contramap(e => Left(Left(e)))
  given Raise[F, rules.UtxoStateDefect] = summon[Raise[F, Defect]].contramap(e => Left(Right(e)))
  given Raise[F, xyz.kd5ujc.scarab.ledger.LedgerDefect] =
    summon[Raise[F, Defect]].contramap(Right(_))
  given ScriptEvaluator[F] = request =>
    cats.Monad[F].unit.map(_ => ScarabEvaluator.default.evaluate(request))
  given Phase2Deferral[F, E] = Phase2Deferral.now

  def judge(globals: Globals, start: S)(program: F[Unit]) =
    Judgment.judge(program, RuleT.Policy.Accumulate)(globals, start).map(_.map(_._1))

/** Alonzo's BBODY on the captures' Alonzo blocks and Preview's first blocks. */
class AlonzoBbodySuite
    extends PreConwayBbodySuite[Alonzo, TPraosBlockHeader](
      "Alonzo",
      ProtocolEra.Alonzo,
      Map(
        "fixtures/eras" -> 192,
        "fixtures/eras transactions" -> 2,
        "fixtures/chain-dep" -> 198,
        "fixtures/chain-dep transactions" -> 2,
        "alonzo-first-20.hex" -> 20,
        "alonzo-first-20.hex transactions" -> 2,
        "alonzo-first-20.hex stopped Release11_1" -> 0,
        "alonzo-first-20.hex stopped Release11_2" -> 1
      ),
      7,
      Vector("alonzo-first-20.hex")
    ):
  import AlonzoRecorded.given

  protected def phase2: EraPhase2[Alonzo] = rules.AlonzoPhase2
  protected def bodies: xyz.kd5ujc.scarab.ledger.era.EraBlockBody[Alonzo] = EraBlockBody.alonzo
  protected def shelleyBodies: xyz.kd5ujc.scarab.ledger.era.ShelleyEraTxBody[Alonzo] =
    xyz.kd5ujc.scarab.ledger.era.EraTxBody.alonzo

  protected def hasReferenceInputs: Boolean = false

  protected def dependences: Vector[Dependence] = Vector(Dependence.Output)

  protected def v1Views(ls: LedgerState[Alonzo]): Bytes =
    LangDepView.encodeLangViews(
      Set(LangDepView.getLanguageView(pparamsOf(ls), xyz.kd5ujc.scarab.plutus.PlutusLanguage.V1))
    )

  protected def recordCase(cases: xyz.kd5ujc.scarab.node.tools.PlutusCases)(
      o: EraPhase2.Observation[Alonzo]
  ): Unit = cases.observeAlonzo(o)

  protected def recordedTxs: Vector[(String, Tx[TxLevel.Top, Alonzo])] =
    (AlonzoRecorded.v1.map(c => AlonzoRecorded.v1Judged(c._1)) ++ AlonzoRecorded.refusals.map(
      _.judged
    ) ++
      AlonzoRecorded.horizon.map(_._1)).map(j => (j.name, j.typed))

  protected def bodyBytes(tx: Tx[TxLevel.Top, Alonzo]): Bytes = tx.body.raw

  protected def hasRefInputsInRecorded: Boolean = false
  protected def returningCollateralParts: Vector[(String, FlatBlock.Transaction)] = Vector.empty

  protected def decodeTx(t: FlatBlock.Transaction): Tx[TxLevel.Top, Alonzo] =
    ok("transaction")(alonzo.AlonzoTx.decode(t, StateLayout.Node11_1))

  protected def horizonCases: Vector[
    (String, NewEpochState[Alonzo], Globals, BigInt, FlatBlock.Transaction, PosixClock, Horizon)
  ] =
    AlonzoRecorded.horizon.map { (j, _) =>
      val nes = NewEpochState
        .es[Alonzo]
        .andThen(xyz.kd5ujc.scarab.ledger.state.EpochState.ls[Alonzo])
        .replace(LedgerState[Alonzo](j.cert, j.state, None))(Build.nes[Alonzo](5, j.pp))
      val parts = FlatBlock.Transaction(
        j.typed.body.raw,
        j.typed.wits.raw,
        j.typed.auxData.map(_.raw),
        j.typed.isValid == IsPhase2Valid.Phase2Valid
      )
      (j.name, nes, j.globals, j.slot, parts, j.clock, j.epochInfo)
    }

  protected def horizonAccepted: Int = AlonzoRecorded.horizon.count(_._2)

  protected def expectedLedgerEnvelope: Either[EnvelopeError, Unit] = Right(())

  protected def eraLedgersInBbody(
      globals: Globals,
      env: rules.LedgersEnv[Alonzo],
      ls: LedgerState[Alonzo],
      block: Block[TPraosBlockHeader, Alonzo],
      context: UtxoContext[Alonzo],
      ctx: TxEnv
  ): Vector[AlonzoBbodyPredFailure[Alonzo]] =
    val run = PreConwayLedgerRun
      .Run[Alonzo, rules.ShelleyLedgersPredFailure[Alonzo], rules.ShelleyLedgersEvent[Alonzo]]
    import RuleT.given
    import run.given
    given ScriptEvaluator[run.F] = run.evaluating(ScarabEvaluator.default)
    given Phase2Deferral[run.F, Alonzo] = Phase2Deferral.now
    val gov = ok("governance")(ShelleyGovStateRecord.fromStored[Alonzo](ls.utxo.gov))
    // LEDGERS one level below the root, as BBODY runs it (`trans @(EraRule "LEDGERS" era)`)
    run
      .judge(globals, (ls, gov, Chain.empty), RuleT.Policy.Accumulate)(
        summon[xyz.kd5ujc.scarab.ledger.rules.Judge[run.F, rules.ShelleyLedgersPredFailure[Alonzo]]]
          .nest(
            rules.AlonzoLedgers.alonzoLedgersTransition[run.F](
              env,
              EraBlockBody.alonzo.txSeqBlockBody(block.blockBody),
              context,
              ctx.verdicts,
              ctx.decoder
            )
          )
      )
      .fold(d => fail(s"defect $d"), _.fold(_.toChain.toVector, _ => Vector.empty))
      .map(rules.EmbedLedgersInBbody.alonzo.wrapFailed)

  protected def utxosOf(f: AlonzoBbodyPredFailure[Alonzo]): Option[AlonzoUtxosPredFailure[Alonzo]] =
    f match
      case AlonzoBbodyPredFailure.ShelleyInAlonzoBbodyPredFailure(
            ShelleyBbodyPredFailure.LedgersFailure(ledgers)
          ) =>
        (ledgers: rules.ShelleyLedgersPredFailure[Alonzo]) match
          case rules.ShelleyLedgersPredFailure.LedgerFailure(ledger) =>
            (ledger: rules.ShelleyLedgerPredFailure[Alonzo]) match
              case rules.ShelleyLedgerPredFailure.UtxowFailure(w) =>
                val utxow: rules.AlonzoUtxowPredFailure[Alonzo] = w
                utxow match
                  case rules.AlonzoUtxowPredFailure.ShelleyInAlonzoUtxowPredFailure(shelley) =>
                    (shelley: rules.ShelleyUtxowPredFailure[Alonzo]) match
                      case rules.ShelleyUtxowPredFailure.UtxoFailure(utxo) =>
                        (utxo: rules.AlonzoUtxoPredFailure[Alonzo]) match
                          case rules.AlonzoUtxoPredFailure.UtxosFailure(u) => Some(u)
                          case _                                           => None
                      case _ => None
                  case _ => None
              case _ => None
      case _ => None

  protected def overlayMajor: Int = 7
  protected def overlayCounted: Boolean = false

  protected def translationOf(e: CollectError[Alonzo]): Option[TranslationError] = e match
    case CollectError.BadTranslation(t) =>
      Some(xyz.kd5ujc.scarab.ledger.era.alonzo.AlonzoTestKit.flatContextError(t))
    case _ => None

  protected def decodeBlock(raw: Bytes, layout: StateLayout): Block[TPraosBlockHeader, Alonzo] =
    ok("Alonzo block")(AlonzoBlock.decodeAlonzo(raw, layout))

  protected def speculatedAhead(
      clock: PosixClock,
      nes: NewEpochState[Alonzo],
      envelope: FlatBlock.Shelley,
      block: Block[TPraosBlockHeader, Alonzo]
  ): Option[ScriptsAhead.Scripts] =
    ScriptsAheadEras.era[Alonzo, TPraosBlockHeader](
      clock,
      nes,
      Some(block),
      p => xyz.kd5ujc.scarab.ledger.era.alonzo.AlonzoPParams.fromStored(p).map(PParams[Alonzo](_)),
      _ => None
    )

  protected def contextsOf(collection: ScriptsAhead.Collection): Option[KeptContexts[Alonzo]] =
    collection match
      case ScriptsAhead.Collection.Contexts(e, kept) =>
        ScriptsAhead.sameEra(e, ShelleyBasedEra.SAlonzo)(kept)

  protected def pparamsOf(ls: LedgerState[Alonzo]): PParams[Alonzo] =
    PParams[Alonzo](ok("parameters")(alonzo.AlonzoPParams.fromStored(ls.utxo.gov.curPParams)))

  protected def clockOf(start: SystemStart, horizon: Horizon, slot: BigInt): PosixClock =
    PosixClock.Extended(slot, PosixClock.Forecast(start, horizon))

  protected def contextOf(
      globals: Globals,
      start: SystemStart,
      horizon: Horizon,
      validation: TxEnv.Validation,
      build: ReferenceBuild
  ): UtxoContext[Alonzo] =
    UtxoContext[Alonzo](
      globals.networkId,
      start,
      horizon,
      validation,
      AlonzoUtxo.injectShelleyFailure(build)
    )

  private def norm(r: AlonzoBlockRun.Result): Norm = r match
    case Left(defect)                                   => Norm.Stopped(defect)
    case Right(Left(AlonzoBlockRun.Refusal.Failed(fs))) => Norm.Refused(fs.toChain.toVector)
    case Right(Left(AlonzoBlockRun.Refusal.Stopped(fs, defect))) =>
      Norm.Halted(fs.toChain.toVector, defect)
    case Right(Right(applied)) =>
      Norm.Applied(applied.state.ls, applied.state.blocksMade, Some(applied.plutus))

  protected def eraRun(
      globals: Globals,
      env: BbodyEnv[Alonzo],
      block: Block[TPraosBlockHeader, Alonzo],
      start: SystemStart,
      horizon: Horizon,
      state: ShelleyBbodyState[Alonzo],
      posix: BigInt => Either[TranslationError, BigInt],
      observe: Option[EraPhase2.Observation[Alonzo] => Unit],
      evaluator: ScriptEvaluator[cats.Id],
      ahead: ContextsAhead[Alonzo]
  ): Ran =
    val body = AlonzoBlockRun.program(
      globals,
      env,
      block,
      start,
      horizon,
      state,
      evaluator,
      Verdicts.Direct,
      ScarabEvaluator.defaultDecoder,
      posix,
      observe.map(AlonzoBlockRun.Observing(_, None)),
      ahead
    )
    val plan = body.prepare
    val planned =
      ok("plan")(plan.resolve(plan.batches.reverse.flatMap(_.reverse).map(plan.execute)))
    Ran(norm(body.serial), norm(planned), plan.batches.map(_.map(_.index)), body.preparable)

  protected def eraBbody(
      globals: Globals,
      env: BbodyEnv[Alonzo],
      block: Block[TPraosBlockHeader, Alonzo],
      context: UtxoContext[Alonzo],
      state: ShelleyBbodyState[Alonzo],
      ctx: TxEnv
  ): Norm =
    val run = BbodyRun[Alonzo]
    import RuleT.given
    import run.given
    val gov = ok("governance")(ShelleyGovStateRecord.fromStored[Alonzo](state.ls.utxo.gov))
    run
      .judge(globals, (state, gov, Chain.empty))(
        AlonzoEraBbody
          .alonzoBbody[run.F, TPraosBlockHeader](env, block, context, ctx.verdicts, ctx.decoder)
      )
      .fold(
        d => fail(s"defect $d"),
        _.fold(
          fs => Norm.Refused(fs.toChain.toVector),
          (b, g, _) =>
            Norm.Applied(
              b.ls.copy[Alonzo](utxo =
                b.ls.utxo
                  .copy[Alonzo](gov =
                    ShelleyGovStateRecord.toStored[Alonzo](
                      g,
                      b.ls.utxo.gov,
                      globals.quorum
                    )
                  )
              ),
              b.blocksMade,
              None
            )
        )
      )

  protected def accepted: Vector[
    (String, NewEpochState[Alonzo], Globals, BigInt, FlatBlock.Transaction, PosixClock, Horizon)
  ] =
    AlonzoRecorded.v1.collect {
      case (c, v) if v.accepted =>
        val j = AlonzoRecorded.v1Judged(c)
        (
          c.name,
          Build.funded(Build.nes[Alonzo](5, c.params), j.known),
          j.globals,
          j.slot,
          transactionOf(c),
          j.clock,
          j.epochInfo
        )
    }

  protected def refused: Vector[
    (
        (
            String,
            NewEpochState[Alonzo],
            Globals,
            BigInt,
            FlatBlock.Transaction,
            PosixClock,
            Horizon
        ),
        PlutusCase,
        String
    )
  ] =
    AlonzoRecorded.v1.collect {
      case (c, v) if !v.accepted =>
        val j = AlonzoRecorded.v1Judged(c)
        (
          (
            c.name,
            Build.funded(Build.nes[Alonzo](5, c.params), j.known),
            j.globals,
            j.slot,
            transactionOf(c),
            j.clock,
            j.epochInfo
          ),
          c,
          v.text
        )
    }

  protected def withMajor(fields: Vector[Bytes], major: Int): Vector[Bytes] =
    fields.updated(13, encoded(Value.UInt(BigInt(major))))

  protected def expectedEnvelope(pp: ProtocolParams): Either[EnvelopeError, Unit] =
    Left(EnvelopeError.ObsoleteNode(12, 11))

/** Babbage's BBODY on the captures' Babbage blocks. */
class BabbageBbodySuite
    extends PreConwayBbodySuite[Babbage, PraosBlockHeader](
      "Babbage",
      ProtocolEra.Babbage,
      Map(
        "fixtures/eras" -> 188,
        "fixtures/eras transactions" -> 2,
        "fixtures/chain-dep" -> 196,
        "fixtures/chain-dep transactions" -> 2
      ),
      6,
      Vector.empty
    ):
  import BabbageRecorded.given

  protected def phase2: EraPhase2[Babbage] = rules.BabbagePhase2
  protected def bodies: xyz.kd5ujc.scarab.ledger.era.EraBlockBody[Babbage] = EraBlockBody.babbage
  protected def shelleyBodies: xyz.kd5ujc.scarab.ledger.era.ShelleyEraTxBody[Babbage] =
    xyz.kd5ujc.scarab.ledger.era.EraTxBody.babbage

  protected def hasReferenceInputs: Boolean = true

  protected def dependences: Vector[Dependence] =
    Vector(Dependence.Output, Dependence.CollateralReturn)

  protected def v1Views(ls: LedgerState[Babbage]): Bytes =
    LangDepView.encodeLangViews(
      Set(LangDepView.getLanguageView(pparamsOf(ls), xyz.kd5ujc.scarab.plutus.PlutusLanguage.V1))
    )

  protected def recordCase(cases: xyz.kd5ujc.scarab.node.tools.PlutusCases)(
      o: EraPhase2.Observation[Babbage]
  ): Unit = cases.observeBabbage(o)

  protected def recordedTxs: Vector[(String, Tx[TxLevel.Top, Babbage])] =
    (BabbageRecorded.v1.map(c => BabbageRecorded.v1Judged(c._1)) ++ BabbageRecorded.refusals.map(
      _.judged
    ) ++
      BabbageRecorded.horizon.map(_._1)).map(j => (j.name, j.typed))

  protected def bodyBytes(tx: Tx[TxLevel.Top, Babbage]): Bytes = tx.body.raw

  protected def hasRefInputsInRecorded: Boolean =
    recordedTxs.exists(_._2.body.referenceInputs.nonEmpty)

  protected def returningCollateralParts: Vector[(String, FlatBlock.Transaction)] =
    recordedTxs
      .filter(_._2.body.collateralReturn.nonEmpty)
      .map((name, tx) =>
        name -> FlatBlock.Transaction(
          tx.body.raw,
          tx.wits.raw,
          tx.auxData.map(_.raw),
          tx.isValid == IsPhase2Valid.Phase2Valid
        )
      )

  protected def decodeTx(t: FlatBlock.Transaction): Tx[TxLevel.Top, Babbage] =
    ok("transaction")(babbage.BabbageTx.decode(t, StateLayout.Node11_1))

  protected def horizonCases: Vector[
    (String, NewEpochState[Babbage], Globals, BigInt, FlatBlock.Transaction, PosixClock, Horizon)
  ] =
    BabbageRecorded.horizon.map { (j, _) =>
      val nes = NewEpochState
        .es[Babbage]
        .andThen(xyz.kd5ujc.scarab.ledger.state.EpochState.ls[Babbage])
        .replace(LedgerState[Babbage](j.cert, j.state, None))(Build.nes[Babbage](5, j.pp))
      val parts = FlatBlock.Transaction(
        j.typed.body.raw,
        j.typed.wits.raw,
        j.typed.auxData.map(_.raw),
        j.typed.isValid == IsPhase2Valid.Phase2Valid
      )
      (j.name, nes, j.globals, j.slot, parts, j.clock, j.epochInfo)
    }

  protected def horizonAccepted: Int = BabbageRecorded.horizon.count(_._2.isEmpty)

  protected def expectedLedgerEnvelope: Either[EnvelopeError, Unit] = Left(
    EnvelopeError.ObsoleteNode(12, 11)
  )

  protected def eraLedgersInBbody(
      globals: Globals,
      env: rules.LedgersEnv[Babbage],
      ls: LedgerState[Babbage],
      block: Block[PraosBlockHeader, Babbage],
      context: UtxoContext[Babbage],
      ctx: TxEnv
  ): Vector[AlonzoBbodyPredFailure[Babbage]] =
    val run = PreConwayLedgerRun
      .Run[Babbage, rules.ShelleyLedgersPredFailure[Babbage], rules.ShelleyLedgersEvent[Babbage]]
    import RuleT.given
    import run.given
    given ScriptEvaluator[run.F] = run.evaluating(ScarabEvaluator.default)
    given Phase2Deferral[run.F, Babbage] = Phase2Deferral.now
    val gov = ok("governance")(ShelleyGovStateRecord.fromStored[Babbage](ls.utxo.gov))
    // LEDGERS one level below the root, as BBODY runs it (`trans @(EraRule "LEDGERS" era)`)
    run
      .judge(globals, (ls, gov, Chain.empty), RuleT.Policy.Accumulate)(
        summon[
          xyz.kd5ujc.scarab.ledger.rules.Judge[run.F, rules.ShelleyLedgersPredFailure[Babbage]]
        ].nest(
          rules.BabbageLedgers.ledgersTransition[run.F](
            env,
            EraBlockBody.babbage.txSeqBlockBody(block.blockBody),
            context,
            ctx.verdicts,
            ctx.decoder
          )
        )
      )
      .fold(d => fail(s"defect $d"), _.fold(_.toChain.toVector, _ => Vector.empty))
      .map(rules.EmbedLedgersInBbody.babbage.wrapFailed)

  protected def utxosOf(
      f: AlonzoBbodyPredFailure[Babbage]
  ): Option[AlonzoUtxosPredFailure[Babbage]] =
    f match
      case AlonzoBbodyPredFailure.ShelleyInAlonzoBbodyPredFailure(
            ShelleyBbodyPredFailure.LedgersFailure(ledgers)
          ) =>
        (ledgers: rules.ShelleyLedgersPredFailure[Babbage]) match
          case rules.ShelleyLedgersPredFailure.LedgerFailure(ledger) =>
            (ledger: rules.ShelleyLedgerPredFailure[Babbage]) match
              case rules.ShelleyLedgerPredFailure.UtxowFailure(w) =>
                val utxow: rules.BabbageUtxowPredFailure[Babbage] = w
                utxow match
                  case rules.BabbageUtxowPredFailure.UtxoFailure(utxo) =>
                    (utxo: rules.BabbageUtxoPredFailure[Babbage]) match
                      case rules.BabbageUtxoPredFailure.AlonzoInBabbageUtxoPredFailure(alonzo) =>
                        (alonzo: rules.AlonzoUtxoPredFailure[Babbage]) match
                          case rules.AlonzoUtxoPredFailure.UtxosFailure(u) => Some(u)
                          case _                                           => None
                      case _ => None
                  case _ => None
              case _ => None
      case _ => None

  protected def overlayMajor: Int = 6
  protected def overlayCounted: Boolean = true

  protected def translationOf(e: CollectError[Babbage]): Option[TranslationError] = e match
    case CollectError.BadTranslation(t) =>
      Some(xyz.kd5ujc.scarab.ledger.era.babbage.BabbageTestKit.flatContextError(t))
    case _ => None

  protected def decodeBlock(raw: Bytes, layout: StateLayout): Block[PraosBlockHeader, Babbage] =
    ok("Alonzo block")(AlonzoBlock.decodeBabbage(raw, layout))

  protected def speculatedAhead(
      clock: PosixClock,
      nes: NewEpochState[Babbage],
      envelope: FlatBlock.Shelley,
      block: Block[PraosBlockHeader, Babbage]
  ): Option[ScriptsAhead.Scripts] =
    ScriptsAheadEras.era[Babbage, PraosBlockHeader](
      clock,
      nes,
      Some(block),
      p =>
        xyz.kd5ujc.scarab.ledger.era.babbage.BabbagePParams.fromStored(p).map(PParams[Babbage](_)),
      b => xyz.kd5ujc.scarab.ledger.era.EraTxBody.babbage.collateralReturn(b)
    )

  protected def contextsOf(collection: ScriptsAhead.Collection): Option[KeptContexts[Babbage]] =
    collection match
      case ScriptsAhead.Collection.Contexts(e, kept) =>
        ScriptsAhead.sameEra(e, ShelleyBasedEra.SBabbage)(kept)

  protected def pparamsOf(ls: LedgerState[Babbage]): PParams[Babbage] =
    PParams[Babbage](ok("parameters")(babbage.BabbagePParams.fromStored(ls.utxo.gov.curPParams)))

  protected def clockOf(start: SystemStart, horizon: Horizon, slot: BigInt): PosixClock =
    PosixClock.Forecast(start, horizon)

  protected def contextOf(
      globals: Globals,
      start: SystemStart,
      horizon: Horizon,
      validation: TxEnv.Validation,
      build: ReferenceBuild
  ): UtxoContext[Babbage] =
    UtxoContext[Babbage](
      globals.networkId,
      start,
      horizon,
      validation,
      BabbageUtxo.injectShelleyFailure(build)
    )

  private def norm(r: BabbageBlockRun.Result): Norm = r match
    case Left(defect)                                    => Norm.Stopped(defect)
    case Right(Left(BabbageBlockRun.Refusal.Failed(fs))) => Norm.Refused(fs.toChain.toVector)
    case Right(Left(BabbageBlockRun.Refusal.Stopped(fs, defect))) =>
      Norm.Halted(fs.toChain.toVector, defect)
    case Right(Right(applied)) =>
      Norm.Applied(applied.state.ls, applied.state.blocksMade, Some(applied.plutus))

  protected def eraRun(
      globals: Globals,
      env: BbodyEnv[Babbage],
      block: Block[PraosBlockHeader, Babbage],
      start: SystemStart,
      horizon: Horizon,
      state: ShelleyBbodyState[Babbage],
      posix: BigInt => Either[TranslationError, BigInt],
      observe: Option[EraPhase2.Observation[Babbage] => Unit],
      evaluator: ScriptEvaluator[cats.Id],
      ahead: ContextsAhead[Babbage]
  ): Ran =
    val body = BabbageBlockRun.program(
      globals,
      env,
      block,
      start,
      horizon,
      state,
      evaluator,
      Verdicts.Direct,
      ScarabEvaluator.defaultDecoder,
      posix,
      observe.map(BabbageBlockRun.Observing(_, None)),
      ahead
    )
    val plan = body.prepare
    val planned =
      ok("plan")(plan.resolve(plan.batches.reverse.flatMap(_.reverse).map(plan.execute)))
    Ran(norm(body.serial), norm(planned), plan.batches.map(_.map(_.index)), body.preparable)

  protected def eraBbody(
      globals: Globals,
      env: BbodyEnv[Babbage],
      block: Block[PraosBlockHeader, Babbage],
      context: UtxoContext[Babbage],
      state: ShelleyBbodyState[Babbage],
      ctx: TxEnv
  ): Norm =
    val run = BbodyRun[Babbage]
    import RuleT.given
    import run.given
    val gov = ok("governance")(ShelleyGovStateRecord.fromStored[Babbage](state.ls.utxo.gov))
    run
      .judge(globals, (state, gov, Chain.empty))(
        AlonzoEraBbody
          .babbageBbody[run.F, PraosBlockHeader](env, block, context, ctx.verdicts, ctx.decoder)
      )
      .fold(
        d => fail(s"defect $d"),
        _.fold(
          fs => Norm.Refused(fs.toChain.toVector),
          (b, g, _) =>
            Norm.Applied(
              b.ls.copy[Babbage](utxo =
                b.ls.utxo
                  .copy[Babbage](gov =
                    ShelleyGovStateRecord.toStored[Babbage](
                      g,
                      b.ls.utxo.gov,
                      globals.quorum
                    )
                  )
              ),
              b.blocksMade,
              None
            )
        )
      )

  protected def accepted: Vector[
    (String, NewEpochState[Babbage], Globals, BigInt, FlatBlock.Transaction, PosixClock, Horizon)
  ] =
    BabbageRecorded.v1.collect {
      case (c, v) if v.accepted =>
        val j = BabbageRecorded.v1Judged(c)
        (
          c.name,
          Build.funded(Build.nes[Babbage](5, c.params), j.known),
          j.globals,
          j.slot,
          transactionOf(c),
          j.clock,
          j.epochInfo
        )
    }

  protected def refused: Vector[
    (
        (
            String,
            NewEpochState[Babbage],
            Globals,
            BigInt,
            FlatBlock.Transaction,
            PosixClock,
            Horizon
        ),
        PlutusCase,
        String
    )
  ] =
    BabbageRecorded.v1.collect {
      case (c, v) if !v.accepted =>
        val j = BabbageRecorded.v1Judged(c)
        (
          (
            c.name,
            Build.funded(Build.nes[Babbage](5, c.params), j.known),
            j.globals,
            j.slot,
            transactionOf(c),
            j.clock,
            j.epochInfo
          ),
          c,
          v.text
        )
    }

  protected def withMajor(fields: Vector[Bytes], major: Int): Vector[Bytes] =
    val version = items(node(fields(9)))(1).original
    fields.updated(9, array(Vector(encoded(Value.UInt(BigInt(major))), version)))

  protected def expectedEnvelope(pp: ProtocolParams): Either[EnvelopeError, Unit] = Right(())

/** The transaction of a V1-context submission as a block holds it. */
private def transactionOf(c: PlutusCase): FlatBlock.Transaction = c.parts
