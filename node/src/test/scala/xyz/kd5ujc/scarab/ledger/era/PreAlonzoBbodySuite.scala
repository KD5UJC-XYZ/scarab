// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era

import cats.syntax.all.*
import java.nio.file.{Files, Path}
import scala.jdk.CollectionConverters.*
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, Node, Value}
import xyz.kd5ujc.scarab.consensus.state.{EraLedgerState, MirrorState, MirrorStep}
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.ledger.{
  Block as FlatBlock,
  BlockFailure,
  Horizon,
  LedgerFailure,
  PlutusStats,
  PredicateFailure,
  ProtocolParams,
  TestLedger,
  Tx as FlatTx,
  TxEnv,
  Utxo,
  UtxoFailure,
  UtxowFailure,
  Verdicts
}
import xyz.kd5ujc.scarab.ledger.era.EraDelegsRun.DelegsEra
import xyz.kd5ujc.scarab.ledger.era.conway.ConwayTestKit.Cb
import xyz.kd5ujc.scarab.ledger.era.rules.{
  AllegraBlockRun,
  BbodyEnv,
  BbodyPredFailure,
  LedgerPredFailure,
  LedgersPredFailure,
  MaryBlockRun,
  MirSigners,
  ShelleyBbodyBlockRun,
  ShelleyBbodyPredFailure,
  ShelleyBbodyState,
  ShelleyBlockRun,
  ShelleyDelegsPredFailure,
  ShelleyLedgerPredFailure,
  ShelleyLedgersPredFailure,
  ShelleyRuleDefect,
  ShelleyUtxowPredFailure,
  UtxoPredFailure
}
import xyz.kd5ujc.scarab.ledger.rules.{EraBlock, EraNes, Globals, Handover, PreConway, Sts, Tick}
import xyz.kd5ujc.scarab.ledger.state.{
  Allegra,
  EpochNo,
  EraTag,
  GovState as StateGovState,
  KeyHash,
  LedgerState,
  Mary,
  NewEpochState,
  Shelley,
  ShelleyBasedEra,
  ShelleyGovState as StoredShelleyGovState,
  SlotNo,
  StakePool,
  UtxoTables,
  Word64
}
import xyz.kd5ujc.scarab.network.FailsOnUncaught
import xyz.kd5ujc.scarab.node.{MirrorSteps, NodeSetup}
import xyz.kd5ujc.scarab.node.mempool.{LocalSubmission, Rejection}
import xyz.kd5ujc.scarab.node.ntc.ReferenceRefusalSuite
import xyz.kd5ujc.scarab.node.ntc.ReferenceRefusalSuite.RefusalEra
import xyz.kd5ujc.scarab.plutus.ScarabEvaluator
import xyz.kd5ujc.scarab.protocol.{Era as ProtocolEra, ReferenceBuild, StateLayout}
import xyz.kd5ujc.scarab.storage.haskell.state.{HaskellState, UtxoCodecs}
import xyz.kd5ujc.scarab.node.ntc.FlatRecordings

/** Shelley's BBODY (`bbodyTransition`, `Shelley/Rules/Bbody.hs:207-238`, cardano-ledger f649f975)
  * for Shelley, Allegra and Mary on the era types, run as the node applies their blocks
  * (`ShelleyBlockRun`, `AllegraBlockRun`, `MaryBlockRun`, each block read by the era's block
  * reader, `ShelleyEraBlock`), held to the flat BBODY the node applied them with before stage 5's
  * switch (`EraBlock.body`, `rules.ShelleyBbody`), under each of the three reference builds:
  *
  *   - the era-walking captures (`fixtures/eras`, `fixtures/chain-dep`): every block of the era
  *     from genesis, in sequence, the era's first block among them. The oracle is the flat BBODY on
  *     the node's ticked state: no ledger state of the reference is recorded for these chains. The
  *     node itself replays the chain (`MirrorSteps`, the node's rules), which since the switch
  *     apply these blocks by the era runs (#85), so under 11.1 the comparison with the node's state
  *     after each block holds the node's whole composition (BBODY's state stamped with the block's
  *     number, the governance record written back, the new-epoch state updated) to the flat BBODY,
  *     block for block. The era-typed state is threaded from block to block (each block's typed
  *     ledger state and blocks made, in the node's state after it, ticked to the next block by the
  *     node's tick), restarting from the node's state at the era's first block (Shelley's built
  *     from the final Byron UTxO as the node builds it) and after a block with no verdict; each
  *     block gives the flat BBODY's verdict and state, and, under 11.1, the build the node replayed
  *     the chain under, the node's state after it. Under 11.2, whose state layout this build does
  *     not implement, a block that registers a pool has no verdict either way (`LayoutNotYet`; one
  *     Shelley block per chain); under Leios a block's pool parameters are read in the Leios
  *     layout, as the node under that build reads them;
  *   - refusals crafted from a captured block's header: another declared body size, hash, or both
  *     (both recorded, the size's first, `:222-224`, the reference reporting the last recorded
  *     first), each as the flat BBODY refuses it; and the block counted for its issuer where the
  *     decentralisation parameter leaves no overlay slot, as the flat rule counts it;
  *   - the era's cases of the reference's refusal corpora (`fixtures/reference/refusals`, recorded
  *     at LEDGER, the root of a submission: no corpus is recorded at BBODY), each put in a block on
  *     its state: BBODY refuses the block for LEDGERS's failure (`LedgersFailure`), whose LEDGER
  *     failures are the flat LEDGER's under each build and, under 11.1 with every check, the
  *     reference's refusal byte for byte.
  *
  * BBODY's own transition is the same at the three builds (it differs only in its signal's type);
  * what differs by build is below it, the injections into LEDGER and UTXO, which the context of the
  * run carries; each case is judged under every build.
  */
abstract class PreAlonzoBbodySuite[E <: EraTag](
    refusalEra: RefusalEra,
    protocolEra: ProtocolEra,
    eraName: String,
    counts: Map[String, (Int, Int, Int)]
)(using
    sbe: ShelleyBasedEra[E],
    pre: PreConway[E],
    record: ShelleyGovStateRecord[E],
    govOf: StateGovState[E] =:= StoredShelleyGovState,
    mirOf: MirSigners[E] =:= Set[Bytes],
    utxowOf: xyz.kd5ujc.scarab.ledger.era.rules.UtxowPredFailure[E] =:= ShelleyUtxowPredFailure[E],
    delegsOf: xyz.kd5ujc.scarab.ledger.era.rules.DelegsPredFailure[E] =:=
      ShelleyDelegsPredFailure[E],
    delegsEra: DelegsEra[E],
    bbodyOf: BbodyPredFailure[E] =:= ShelleyBbodyPredFailure[E],
    ledgersOf: LedgersPredFailure[E] =:= ShelleyLedgersPredFailure[E],
    ledgerOf: LedgerPredFailure[E] =:= ShelleyLedgerPredFailure[E]
) extends FailsOnUncaught,
      FlatBlockRecorded:
  import PreAlonzoUtxoSuite.{mismatch, rewardAccount}

  protected def recordingName: String = s"pre-alonzo-bbody-${eraName.toLowerCase}.jsonl"

  protected def ok[A](what: String)(e: Either[?, A]): A = e.fold(x => fail(s"$what: $x"), identity)

  private val builds: Vector[ReferenceBuild] = ReferenceBuild.values.toVector

  // ---- what each era gives

  /** The era's block run. */
  protected val run: ShelleyBbodyBlockRun[E]

  /** The era's block reader. */
  protected def readBlock(
      raw: Bytes,
      layout: StateLayout
  ): Either[AlonzoBlockError, ShelleyEraBlock.Read[E]]

  /** TPraos's header classes at the era. */
  protected def header
      : EraBlockHeader[TPraosBlockHeader, E] & TPraosEraBlockHeader[TPraosBlockHeader, E]

  /** The captured blocks of the era each chain's rules give no verdict on under a build: those that
    * register a pool under 11.2, whose state layout this build does not implement
    * (`LedgerFailure.LayoutNotYet`, the flat rules' too; the node's setup refuses that build).
    */
  protected def stopped: Map[(String, ReferenceBuild), Int]

  /** An era failure of UTXO as the flat failure it projects to. */
  protected def projectUtxo(f: UtxoPredFailure[E]): UtxoFailure

  // ---- one block both ways

  /** A block to judge: its bytes, the state it is judged on, the network's rules, the node's state
    * after it (where the chain gives one) and its pool parameters' layout.
    */
  private final case class Case(
      what: String,
      raw: Bytes,
      ticked: NewEpochState[E],
      globals: Globals,
      transition: xyz.kd5ujc.scarab.ledger.rules.Hfc.Transition,
      layout: StateLayout
  ):
    lazy val flat: FlatBlock.Shelley = FlatBlock.decodeShelley(raw) match
      case Right(b: FlatBlock.Shelley) => b
      case other                       => fail(s"$what: not a Shelley block: $other")
    def horizon: Horizon = BabbageRecorded.covering(globals)

  /** The ledger state of `c` stamped with its block's number, as the node stamps it. */
  private def stamped(c: Case): LedgerState[E] =
    val ls = c.ticked.es.ls
    ls.copy[E](utxo =
      ls.utxo.copy[E](utxo = UtxoTables(ls.utxo.utxo.utxo.at(c.flat.header.blockNo.toLong)))
    )

  private def paramsOf(ls: LedgerState[E]): PParams[E] =
    ok("parameters")(record.pparams(govOf(ls.utxo.gov).curPParams))

  private def envOf(c: Case): BbodyEnv[E] =
    BbodyEnv[E](paramsOf(c.ticked.es.ls), c.ticked.es.chainAccount)

  /** A run's result as the suite compares it. */
  private enum Norm:
    case Stopped(defect: ShelleyRuleDefect)
    case Refused(failures: Vector[ShelleyBbodyPredFailure[E]])
    case Halted(failures: Vector[ShelleyBbodyPredFailure[E]], defect: ShelleyRuleDefect)
    case Applied(ls: LedgerState[E], made: xyz.kd5ujc.scarab.ledger.state.BlocksMade)

  /** The era's block run on `c`, its block read by the era's reader, every check validated: on
    * BBODY's environment as the reference makes it, and on the parameters in force read with their
    * record as the node runs it (`bbodyIn`, which its read of the governance state takes for that
    * very record, #85), the same result.
    */
  private def eraRun(c: Case): Norm =
    val read = ok(s"${c.what}: read")(readBlock(c.raw, c.layout))
    assertEquals(read.envelope, c.flat, s"${c.what}: the envelope")
    val r = run
    val state = ShelleyBbodyState[E](stamped(c), c.ticked.bcur)
    val direct = norm(r)(
      r.bbody[TPraosBlockHeader](
        c.globals,
        envOf(c),
        read.block,
        c.globals.systemStart,
        c.horizon,
        state,
        Verdicts.Direct,
        ScarabEvaluator.defaultDecoder
      )(using header, header)
    )
    val params = ok("parameters")(r.readPParams(govOf(c.ticked.es.ls.utxo.gov).curPParams))
    val node = norm(r)(
      r.bbodyIn[TPraosBlockHeader](
        c.globals,
        params,
        c.ticked.es.chainAccount,
        read.block,
        c.globals.systemStart,
        c.horizon,
        state,
        Verdicts.Direct,
        ScarabEvaluator.defaultDecoder
      )(using header, header)
    )
    assertEquals(node, direct, s"${c.what}: the run on the parameters read with their record")
    direct

  private def norm(r: ShelleyBbodyBlockRun[E])(result: r.Result): Norm =
    result match
      case Left(defect) => Norm.Stopped(defect)
      case Right(Left(refusal: r.Refusal)) =>
        val fs = refusal.failures.toNonEmptyList.toList.toVector.map(f => bbodyOf(f))
        refusal match
          case r.Refusal.Failed(_)          => Norm.Refused(fs)
          case r.Refusal.Stopped(_, defect) => Norm.Halted(fs, defect)
      case Right(Right(applied)) => Norm.Applied(applied.state.ls, applied.state.blocksMade)

  /** The flat BBODY as the node applies the block (`EraBlock.body`, every check validated). */
  private def flatNode(c: Case): Either[BlockFailure, NewEpochState[E]] =
    val ctx = EraBlock.Context(
      c.globals,
      c.transition,
      0L,
      evaluator = ScarabEvaluator.default,
      decoder = ScarabEvaluator.defaultDecoder
    )
    EraBlock.body(ctx)(
      c.ticked,
      c.flat.header,
      c.flat,
      EraBlock.decode(c.flat),
      PlutusStats.zero
    ) match
      case EraBlock.Outcome.Refused(failure) => Left(failure)
      case EraBlock.Outcome.Applied(nes: EraNes.InEra[e], _) =>
        NewEpochState
          .retype(nes.era, sbe)(nes.nes)
          .fold(fail(s"${c.what}: the flat rules left the era"))(Right(_))
      case other => fail(s"${c.what}: the flat rules' $other")

  /** A failure in the form the suite compares. */
  private enum Compared derives CanEqual:
    case Block(failure: BlockFailure)
    case Ledgers

  /** A failure as the recordings hold it: its compared form as text, with no space. */
  private def comparedCell(c: Compared): String = c.toString.replace(" ", "")

  private def flatCompared(f: BlockFailure): Compared = f match
    case BlockFailure.Tx(_) => Compared.Ledgers
    case other              => Compared.Block(other)

  private def eraCompared(f: ShelleyBbodyPredFailure[E]): Compared = f match
    case ShelleyBbodyPredFailure.WrongBlockBodySizeBBODY(_) |
        ShelleyBbodyPredFailure.InvalidBodyHashBBODY(_) =>
      Compared.Block(BlockFailure.BodyCommitment)
    case ShelleyBbodyPredFailure.LedgersFailure(_) => Compared.Ledgers

  /** The era run and the flat BBODY on `c`: the same verdict, and the same ledger state and blocks
    * made after an admitted block (also compared with `node`, the node's state after it, where
    * given). The era run's result.
    */
  private def judged(c: Case, node: Option[NewEpochState[E]] = None): Norm =
    val era = eraRun(c)
    (era, flatNode(c)) match
      case (Norm.Applied(ls, made), Right(flat)) =>
        assertEquals(ls, flat.es.ls, s"${c.what}: the ledger state")
        assertEquals(made, flat.bcur, s"${c.what}: the blocks made")
        node.foreach { n =>
          val nls = n.es.ls
          assertEquals(ls.utxo.utxo.utxo.toMap, nls.utxo.utxo.utxo.toMap, s"${c.what}: the UTxO")
          assertEquals(
            ls.copy[E](utxo = ls.utxo.copy(utxo = nls.utxo.utxo)),
            nls,
            s"${c.what}: the node's ledger state"
          )
          assertEquals(made, n.bcur, s"${c.what}: the node's blocks made")
        }
      case (Norm.Refused(fs), Left(f)) =>
        // the reference reports the last recorded failure first: the flat rules' one failure is
        // the first the era run recorded, its last
        assertEquals(fs.map(eraCompared).lastOption, Some(flatCompared(f)), s"${c.what}: refused")
      // a defect of the rules below BBODY with no failure before it: no verdict, where the flat
      // rules refuse the block for the same defect
      case (Norm.Stopped(ShelleyRuleDefect.Ledger(cause: LedgerFailure)), Left(f)) =>
        assertEquals(f, BlockFailure.Tx(cause), s"${c.what}: the stop")
      // the failures recorded before such a defect: the block refused on them
      case (Norm.Halted(fs, ShelleyRuleDefect.Ledger(_)), Left(f)) =>
        assertEquals(fs.map(eraCompared).lastOption, Some(flatCompared(f)), s"${c.what}: halted")
      case (e, f) => fail(s"${c.what}: the era run's $e, the flat rules' $f")
    val cell = era match
      case Norm.Applied(ls, made) =>
        s"A:${FlatBlockRecordings.state(ls)}:${FlatBlockRecordings.made(made)}"
      case Norm.Refused(fs) => s"R:${comparedCell(eraCompared(fs.last))}"
      case Norm.Stopped(ShelleyRuleDefect.Ledger(cause: LedgerFailure)) =>
        s"S:${FlatRecordings.digest(Bytes.fromArray(cause.toString.getBytes("UTF-8")))}"
      case Norm.Halted(fs, ShelleyRuleDefect.Ledger(cause: LedgerFailure)) =>
        s"H:${comparedCell(eraCompared(fs.last))}:" +
          FlatRecordings.digest(Bytes.fromArray(cause.toString.getBytes("UTF-8")))
      case other => fail(s"${c.what}: the era run's $other")
    recordedAs(s"${c.what} (${c.globals.ledger.referenceBuild})", Vector(cell))
    era

  // ---- the era-walking captures

  private def lines(path: Path): Vector[Bytes] =
    Files
      .readAllLines(path)
      .asScala
      .toVector
      .map(_.trim)
      .filter(_.nonEmpty)
      .map(l => ok(s"$path")(Bytes.fromHex(l)))

  /** A captured block of the era: where it is in the chain, its bytes, the node's state before it
    * and after it.
    */
  private final case class Captured(
      index: Int,
      raw: Bytes,
      flat: FlatBlock.Shelley,
      before: MirrorState,
      after: NewEpochState[E]
  )

  private final case class Replayed(
      dir: String,
      setup: NodeSetup,
      blocks: Vector[Captured]
  )

  private def nesOf(m: MirrorState): Option[NewEpochState[E]] =
    MirrorStep.nesOf(m) match
      case Some(i: EraNes.InEra[e]) => NewEpochState.retype(i.era, sbe)(i.nes)
      case _                        => None

  /** The chain in `dir` replayed from genesis by the node's rules, its blocks of the era kept. */
  private def chainOf(dir: String): Replayed =
    val setup =
      ok(dir)(NodeSetup.fromDirectory(ReferenceBuild.Release11_1)(Path.of(dir, "genesis")))
    val geometry = setup.geometry
    val kept = lines(Path.of(dir, "blocks.hex")).zipWithIndex
      .foldLeft((setup.mirrorStart, Vector.empty[Captured])) { case ((state, acc), (raw, i)) =>
        val what = s"$dir block $i"
        val block = ok(what)(FlatBlock.decode(raw, geometry.byron.epochSlots))
        val next = ok(what)(MirrorSteps.block(setup, state, block.header, raw))
        block match
          case b: FlatBlock.Shelley if b.era == protocolEra =>
            val after = nesOf(next).getOrElse(fail(s"$what: the node left the era"))
            (next, acc :+ Captured(i, raw, b, state, after))
          case _ => (next, acc)
      }
      ._2
    Replayed(dir, setup, kept)

  private lazy val chains: Vector[Replayed] =
    Vector("fixtures/eras", "fixtures/chain-dep").map(chainOf)

  /** The case of `block`, ticked from `from` to its slot by the node's tick. */
  private def tickedCase(
      what: String,
      chain: Replayed,
      globals: Globals,
      block: Captured,
      from: EraNes
  ): Case =
    val transition = chain.setup.praos.forks.transition(chain.setup.geometry.k)
    val ctx = EraBlock.Context(
      globals,
      transition,
      MirrorStep.afterVotingOf(block.before),
      evaluator = ScarabEvaluator.default,
      decoder = ScarabEvaluator.defaultDecoder
    )
    val stampedNes = EraNes.mapUtxo(from)(_.at(block.flat.header.blockNo.toLong))
    // the pool parameters read in the build's layout, as the node under the build reads them;
    // 11.2's, which this build does not implement yet, as the replay's
    val layout = StateLayout
      .of(globals.ledger.referenceBuild)
      .getOrElse(block.before.ext.layout.stateLayout)
    ok(s"$what tick")(EraBlock.ticked(ctx)(stampedNes, block.flat.header, block.flat)) match
      case i: EraNes.InEra[e] =>
        NewEpochState
          .retype(i.era, sbe)(i.nes)
          .fold(fail(s"$what: ticked into ${i.era}"))(n =>
            Case(what, block.raw, n, globals, transition, layout)
          )

  /** The node's state before `block`: its new-epoch state, or, before the first block of Shelley,
    * the state the reference's translation builds from the final Byron UTxO (`Handover`), as the
    * node builds it (`MirrorRules`), in the node's layout.
    */
  private def nodeBefore(what: String, chain: Replayed, globals: Globals, block: Captured): EraNes =
    MirrorStep.nesOf(block.before).getOrElse {
      val context = chain.setup.handOver.getOrElse(fail(s"$what: no hand-over context"))
      val utxo = block.before.ext.ledgerState.state match
        case EraLedgerState.ByronCurrent(state) =>
          state.ledger.getOrElse(fail(s"$what: no Byron ledger")).utxo
        case other => fail(s"$what: neither a Shelley-based nor a Byron state: $other")
      val epoch = ok("epoch")(EpochNo.fromBigInt(globals.epochOf(block.flat.header.slot)))
      EraNes.InEra(
        ShelleyBasedEra.SShelley,
        ok(s"$what hand-over")(
          Handover.toShelley(context, epoch, utxo, block.before.ext.layout.stateLayout)
        )
      )
    }

  recordedTest(
    "chains",
    s"$eraName: the captures' blocks from genesis in sequence, as the flat BBODY and the node"
  ) {
    builds.foreach { build =>
      chains.foreach { chain =>
        val globals =
          Globals(chain.setup.globals.copy(referenceBuild = build), chain.setup.geometry)
        // the era-typed state threaded: each block's typed ledger state and blocks made, in the
        // node's state after it, the next block ticked from it where it is the era's block just
        // before; the era's first block ticked from the node's state, of the era before
        val (_, counted) =
          chain.blocks.foldLeft((Option.empty[(Int, NewEpochState[E])], (0, 0))) {
            case ((typed, counted), block) =>
              val what = s"${chain.dir} block ${block.index} ($build)"
              val from = typed
                .collect { case (i, nes) if i == block.index - 1 => EraNes.InEra(sbe, nes) }
                .getOrElse(nodeBefore(what, chain, globals, block))
              val c = tickedCase(what, chain, globals, block, from)
              // the node replayed the chain under 11.1, so its state is compared under 11.1
              judged(c, Option.when(build == ReferenceBuild.Release11_1)(block.after)) match
                case Norm.Applied(ls, made) =>
                  val threaded =
                    block.after.copy[E](bcur = made, es = block.after.es.copy[E](ls = ls))
                  (
                    Some(block.index -> threaded),
                    (counted._1 + (if made != c.ticked.bcur then 1 else 0), counted._2)
                  )
                // no verdict, as the flat rules give none under this build (`judged`); the node,
                // which runs 11.1, applied it, and the next block is ticked from its state
                case Norm.Stopped(_) => (None, (counted._1, counted._2 + 1))
                case other           => fail(s"$what: $other")
          }
        assertEquals(
          (chain.blocks.size, chain.blocks.map(_.flat.transactions.size).sum, counted._1),
          counts(chain.dir),
          s"${chain.dir} ($build): blocks of the era, their transactions, blocks counted"
        )
        assertEquals(
          counted._2,
          stopped.getOrElse((chain.dir, build), 0),
          s"${chain.dir} ($build): blocks with no verdict ${counted._2}"
        )
      }
    }
  }

  // ---- blocks crafted from a captured block

  private def node(raw: Bytes): Node = ok("cbor")(Cbor.decode(raw, Cbor.Limits.Unbounded))

  private def items(n: Node): Vector[Node] = n.value match
    case Value.Arr(xs) => xs
    case other         => fail(s"not an array: $other")

  /** The block `raw` with its body's three parts and its header body's fields as `body` and
    * `header` make them, every other item the bytes it was read as.
    */
  private def crafted(raw: Bytes)(
      body: Vector[Bytes] => Vector[Bytes],
      header: (Vector[Bytes], Vector[Bytes]) => Vector[Bytes]
  ): Bytes =
    val outer = items(node(raw))
    val inner = items(outer(1))
    val signed = items(inner(0))
    val parts = body(inner.drop(1).map(_.original))
    val newHeader =
      Cb.arr(Cb.arr(header(items(signed(0)).map(_.original), parts)*), signed(1).original)
    Cb.arr(outer(0).original, Cb.arr((newHeader +: parts)*))

  /** The header body's field of the declared body size; the hash is the next. */
  private val sizeField = 7

  /** A header body's fields declaring the size and hash of the body `parts`. */
  private def committing(fields: Vector[Bytes], parts: Vector[Bytes]): Vector[Bytes] =
    fields
      .updated(sizeField, Cb.uint(BigInt(parts.map(_.size).sum)))
      .updated(
        sizeField + 1,
        Cb.bytes(Blake2b.hash256.hash(Bytes(parts.flatMap(p => Blake2b.hash256.hash(p).value))))
      )

  /** `block` of `chain` ticked from the node's state before it, under `build`. */
  private def nodeCase(chain: Replayed, block: Captured, build: ReferenceBuild): Case =
    val globals = Globals(chain.setup.globals.copy(referenceBuild = build), chain.setup.geometry)
    val what = s"${chain.dir} block ${block.index} ($build)"
    tickedCase(what, chain, globals, block, nodeBefore(what, chain, globals, block))

  /** The first captured block of the era with a transaction that the era run admits under every
    * build (a block that registers a pool has no verdict under 11.2, [[stopped]]).
    */
  private lazy val template: (Replayed, Captured) =
    val chain = chains.head
    chain -> chain.blocks
      .find(b =>
        b.flat.transactions.nonEmpty &&
          builds.forall(build => eraRun(nodeCase(chain, b, build)).isInstanceOf[Norm.Applied])
      )
      .getOrElse(fail("no captured block of the era with a transaction admitted every way"))

  private def templateCase(build: ReferenceBuild): Case =
    val (chain, block) = template
    nodeCase(chain, block, build).copy(what = s"template ($build)")

  recordedTest(
    "commitment",
    s"$eraName: another declared body size, hash or both, refused as the flat BBODY refuses it"
  ) {
    builds.foreach { build =>
      val base = templateCase(build)
      val otherHash = Cb.bytes(Bytes(Vector.fill(32)(7.toByte)))
      def craftedCase(what: String)(f: (Vector[Bytes], Vector[Bytes]) => Vector[Bytes]) =
        base.copy(what = s"$what ($build)", raw = crafted(base.raw)(identity, f))
      val size = base.flat.bodySize
      val sized =
        craftedCase("another size")((fs, _) => fs.updated(sizeField, Cb.uint(BigInt(size + 1))))
      val hashed = craftedCase("another hash")((fs, _) => fs.updated(sizeField + 1, otherHash))
      val both = craftedCase("both")((fs, _) =>
        fs.updated(sizeField, Cb.uint(BigInt(size + 1))).updated(sizeField + 1, otherHash)
      )
      judged(sized) match
        case Norm.Refused(Vector(ShelleyBbodyPredFailure.WrongBlockBodySizeBBODY(m))) =>
          assertEquals((m.supplied, m.expected), (size, size + 1), sized.what)
        case other => fail(s"${sized.what}: $other")
      judged(hashed) match
        case Norm.Refused(Vector(ShelleyBbodyPredFailure.InvalidBodyHashBBODY(m))) =>
          assertEquals(m.supplied.bytes, base.flat.bodyHash, hashed.what)
          assertEquals(m.expected.bytes, Bytes(Vector.fill(32)(7.toByte)), hashed.what)
        case other => fail(s"${hashed.what}: $other")
      // both recorded, the size's first (`Shelley/Rules/Bbody.hs:222-224`, cardano-ledger
      // f649f975), then LEDGERS, which admits the block; the reference reports the last first
      judged(both) match
        case Norm.Refused(
              Vector(
                ShelleyBbodyPredFailure.InvalidBodyHashBBODY(_),
                ShelleyBbodyPredFailure.WrongBlockBodySizeBBODY(_)
              )
            ) =>
          ()
        case other => fail(s"${both.what}: $other")
      // the template itself is admitted
      assert(judged(base).isInstanceOf[Norm.Applied], base.what)
    }
  }

  /** `nes` with its parameters in force changed by `f`. */
  private def withParams(nes: NewEpochState[E])(f: ProtocolParams => ProtocolParams) =
    NewEpochState
      .es[E]
      .andThen(xyz.kd5ujc.scarab.ledger.state.EpochState.ls[E])
      .andThen(LedgerState.utxo[E])
      .andThen(pre.curPParams)
      .modify(f)(nes)

  recordedTest(
    "overlay",
    s"$eraName: a block counted for its issuer where no slot is the overlay schedule's"
  ) {
    builds.foreach { build =>
      val base = templateCase(build)
      val c = base.copy(
        what = s"d = 0 ($build)",
        ticked = withParams(base.ticked)(_.copy(d = xyz.kd5ujc.scarab.codec.Rational.zero))
      )
      val pool = ok("issuer")(
        KeyHash.fromBytes[StakePool](Blake2b.hash224.hash(c.flat.header.issuerVkey))
      )
      judged(c) match
        case Norm.Applied(_, made) =>
          assertEquals(
            made.blocks.get(pool),
            Some(Word64.fromUnsigned(c.ticked.bcur.blocks.get(pool).fold(1L)(_.bits + 1))),
            c.what
          )
        case other => fail(s"${c.what}: $other")
      // under the template's own parameters, the block is or is not counted as the flat rule
      // counts it (`judged`)
      val _ = judged(base)
    }
  }

  // ---- the refusal corpora's cases in a block

  /** An era failure of LEDGER as the flat failure the node's refusal encoder writes. */
  private def flatLOf(f: ShelleyLedgerPredFailure[E]): PredicateFailure = f match
    case ShelleyLedgerPredFailure.UtxowFailure(w) =>
      PreAlonzoUtxowSuite
        .shelleyOf[E](utxowOf(w))
        .fold(u => PredicateFailure.utxo(projectUtxo(u)), PredicateFailure.utxow)
    case ShelleyLedgerPredFailure.DelegsFailure(d) => EraDelegsRun.flatOf[E](delegsOf(d))
    case ShelleyLedgerPredFailure.ShelleyWithdrawalsMissingAccounts(m) =>
      PredicateFailure.WithdrawalsMissingAccounts(m.map((a, c) => rewardAccount(a) -> c.value))
    case ShelleyLedgerPredFailure.ShelleyIncompleteWithdrawals(ms) =>
      PredicateFailure.IncompleteWithdrawals(
        ms.toSortedMap.toMap.map((a, m) => rewardAccount(a) -> mismatch(m)(_.value))
      )

  /** A flat failure as the era's projects: Allegra's outputs too big carry no sizes. */
  private def seen(f: PredicateFailure): PredicateFailure = f match
    case PredicateFailure.Utxow(UtxowFailure.Utxo(UtxoFailure.OutputTooBig(outs))) =>
      PredicateFailure.utxo(UtxoFailure.OutputTooBig(outs.map((_, _, o) => (0, 0, o))))
    case other => other

  /** A corpus case: its block's case, its transaction as the flat decoder reads it, and the
    * reference's refusal.
    */
  private final case class Recorded(c: Case, tx: FlatTx, reason: Bytes)

  /** The era's corpus cases, each transaction in a block of its own after the template's header, at
    * the case's slot, the header declaring the body's size and hash, on the case's state ticked to
    * that slot, under `build`.
    */
  private def recorded(build: ReferenceBuild): Vector[Recorded] =
    val loaded = ok("the refusal corpus")(
      ReferenceRefusalSuite.load(Path.of("fixtures/reference/refusals"))
    )
    val (chain, block) = template
    val transition = chain.setup.praos.forks.transition(chain.setup.geometry.k)
    loaded.corpora.filter(_.era == refusalEra).flatMap { corpus =>
      val setup = ok(s"${corpus.path} genesis")(
        NodeSetup.fromFiles(corpus.build)(name => corpus.genesis.get(name).map(_.toArray))
      )
      val globals = Globals(setup.globals.copy(referenceBuild = build), setup.geometry)
      val codecs = ok(s"${corpus.path} layout")(ReferenceRefusalSuite.stateCodecs(corpus.build))
      corpus.cases.map { rc =>
        val what = s"${corpus.path}/${rc.label} ($build)"
        val nes = ok(s"$what state")(
          codecs.newEpochState[E].decodeBytes(corpus.states(rc.state), HaskellState.limits)
        )
        val known = ok(s"$what UTxO")(UtxoCodecs.utxo.decodeBytes(corpus.utxos(rc.utxo)))
        val funded = NewEpochState
          .ledger[E]
          .modify(ls => ls.copy[E](utxo = ls.utxo.copy(utxo = UtxoTables(Utxo.fromMap(known)))))(
            nes
          )
        val slot = rc.tipSlot + 1
        val ticked = ok(s"$what tick")(
          Sts(Tick.sts[E])(globals, (), funded, ok("slot")(SlotNo.fromBigInt(slot)))
        )
        val bytes = ok(s"$what item")(LocalSubmission.unwrap(rc.item)).raw
        val parts = ok(s"$what parts")(
          FlatTx.envelopeParts(ok(s"$what CBOR")(Cbor.decode(bytes)), protocolEra)
        )
        val aux = parts.auxiliaryData.fold(Cb.map())(a => Cb.map(Cb.uint(0) -> a))
        val raw = crafted(block.raw)(
          _ => Vector(Cb.arr(parts.body), Cb.arr(parts.witnesses), aux),
          (fields, ps) => committing(fields.updated(1, Cb.uint(slot)), ps)
        )
        Recorded(
          Case(what, raw, ticked, globals, transition, StateLayout.Node11_1),
          ok(s"$what flat")(FlatTx.fromBlock(parts, protocolEra)),
          rc.reason
        )
      }
    }

  recordedTest(
    "corpus",
    s"$eraName: the refusal corpora's cases in a block, refused for LEDGERS's failures, the reference's bytes"
  ) {
    builds.foreach { build =>
      val cases = recorded(build)
      assertEquals(cases.size, 8, build.toString)
      cases.foreach { r =>
        val c = r.c
        val failures = judged(c) match
          case Norm.Refused(fs) =>
            fs.map {
              case ShelleyBbodyPredFailure.LedgersFailure(l) =>
                ledgersOf(l) match
                  case ShelleyLedgersPredFailure.LedgerFailure(f) => ledgerOf(f)
              case other => fail(s"${c.what}: BBODY's own $other")
            }
          case other => fail(s"${c.what}: $other")
        // LEDGERS's failures in BBODY are the flat LEDGER's under the build
        val flat = PreConwayLedgerRun.flatLedger[E](
          c.globals,
          TestLedger.env.copy(
            slot = c.flat.header.slot,
            epoch = c.globals.epochOf(c.flat.header.slot),
            network = c.globals.networkId.wire,
            firstSlotNextEpoch = c.globals.firstSlot(c.globals.epochOf(c.flat.header.slot) + 1),
            stabilityWindow = c.globals.stabilityWindow,
            updateQuorum = c.globals.quorum,
            validation = TxEnv.Validation.All,
            referenceBuild = build
          ),
          c.ticked.es.chainAccount,
          stamped(c),
          r.tx
        ) match
          case xyz.kd5ujc.scarab.ledger.rules.RuleT.Outcome.Refused(fs) =>
            fs.toList.map(seen)
          case other => fail(s"${c.what}: the flat LEDGER's $other")
        assertEquals(failures.map(flatLOf).toList, flat, c.what)
        // and under 11.1, the reference's refusal byte for byte
        if build == ReferenceBuild.Release11_1 then
          val encoded = xyz.kd5ujc.scarab.node.ntc.FlatRefusal.reasonItem(
            Rejection.Ledger(
              LedgerFailure.Rejected(
                r.tx.body.id,
                cats.data.NonEmptyChain
                  .fromSeq(failures.map(flatLOf))
                  .getOrElse(fail(s"${c.what}: no failure"))
              )
            ),
            Some(protocolEra)
          )
          assertEquals(encoded, Right(r.reason), c.what)
      }
    }
  }

/** Shelley's BBODY at Shelley. */
class ShelleyEraBbodySuite
    extends PreAlonzoBbodySuite[Shelley](
      RefusalEra.Shelley,
      ProtocolEra.Shelley,
      "Shelley",
      Map("fixtures/eras" -> (100, 2, 0), "fixtures/chain-dep" -> (100, 2, 0))
    ):
  import PreAlonzoUtxoSuite.{flatPpupOf, flatShelleyOf}
  protected val run: ShelleyBbodyBlockRun[Shelley] = ShelleyBlockRun
  protected def stopped: Map[(String, ReferenceBuild), Int] =
    Map(
      ("fixtures/eras", ReferenceBuild.Release11_2) -> 1,
      ("fixtures/chain-dep", ReferenceBuild.Release11_2) -> 1
    )
  protected def readBlock(
      raw: Bytes,
      layout: StateLayout
  ): Either[AlonzoBlockError, ShelleyEraBlock.Read[Shelley]] =
    ShelleyEraBlock.readShelley(raw, layout)
  protected def header: EraBlockHeader[TPraosBlockHeader, Shelley] &
    TPraosEraBlockHeader[TPraosBlockHeader, Shelley] =
    TPraosBlockHeader.shelley
  protected def projectUtxo(f: UtxoPredFailure[Shelley]): UtxoFailure =
    flatShelleyOf[Shelley](f)(flatPpupOf[Shelley])

/** Shelley's BBODY at Allegra. */
class AllegraEraBbodySuite
    extends PreAlonzoBbodySuite[Allegra](
      RefusalEra.Allegra,
      ProtocolEra.Allegra,
      "Allegra",
      Map("fixtures/eras" -> (100, 1, 0), "fixtures/chain-dep" -> (100, 1, 0))
    ):
  import PreAlonzoUtxoSuite.{flatAllegraOf, flatPpupOf}
  protected val run: ShelleyBbodyBlockRun[Allegra] = AllegraBlockRun
  protected def stopped: Map[(String, ReferenceBuild), Int] = Map.empty
  protected def readBlock(
      raw: Bytes,
      layout: StateLayout
  ): Either[AlonzoBlockError, ShelleyEraBlock.Read[Allegra]] =
    ShelleyEraBlock.readAllegra(raw, layout)
  protected def header: EraBlockHeader[TPraosBlockHeader, Allegra] &
    TPraosEraBlockHeader[TPraosBlockHeader, Allegra] =
    TPraosBlockHeader.allegra
  protected def projectUtxo(f: UtxoPredFailure[Allegra]): UtxoFailure =
    flatAllegraOf[Allegra](f)(flatPpupOf[Allegra])

/** Shelley's BBODY at Mary. */
class MaryEraBbodySuite
    extends PreAlonzoBbodySuite[Mary](
      RefusalEra.Mary,
      ProtocolEra.Mary,
      "Mary",
      Map("fixtures/eras" -> (98, 1, 98), "fixtures/chain-dep" -> (96, 1, 96))
    ):
  import PreAlonzoUtxoSuite.{flatAllegraOf, flatPpupOf}
  protected val run: ShelleyBbodyBlockRun[Mary] = MaryBlockRun
  protected def stopped: Map[(String, ReferenceBuild), Int] = Map.empty
  protected def readBlock(
      raw: Bytes,
      layout: StateLayout
  ): Either[AlonzoBlockError, ShelleyEraBlock.Read[Mary]] = ShelleyEraBlock.readMary(raw, layout)
  protected def header
      : EraBlockHeader[TPraosBlockHeader, Mary] & TPraosEraBlockHeader[TPraosBlockHeader, Mary] =
    TPraosBlockHeader.mary
  protected def projectUtxo(f: UtxoPredFailure[Mary]): UtxoFailure =
    flatAllegraOf[Mary](f)(flatPpupOf[Mary])
