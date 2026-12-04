// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era

import cats.{Functor, Monad}
import cats.data.{Chain, NonEmptyChain}
import cats.mtl.{Raise, Stateful, Tell}
import cats.syntax.all.*
import java.nio.file.Path
import monocle.Lens
import munit.FunSuite
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, Node, Value as CborValue}
import xyz.kd5ujc.scarab.ledger.{
  Block,
  LedgerDefect,
  LedgerFailure,
  PlutusStats,
  PpupFailure,
  PredicateFailure,
  ProtocolParams,
  RewardAccount,
  TestLedger,
  Tx as FlatTx,
  TxEnv,
  TxIn,
  TxOut as FlatTxOut,
  Utxo,
  UtxoFailure,
  UtxowFailure
}
import xyz.kd5ujc.scarab.ledger.era.allegra.AllegraTx
import xyz.kd5ujc.scarab.ledger.era.mary.MaryTx
import xyz.kd5ujc.scarab.ledger.era.rules.{
  AllegraUtxo,
  AllegraUtxoEvent,
  AllegraUtxoPredFailure,
  InjectShelleyUtxoFailure,
  MaryUtxo,
  PpupPredFailure,
  ShelleyPpupPredFailure,
  ShelleyUtxo,
  ShelleyUtxoEvent,
  ShelleyUtxoPredFailure,
  UtxoContext,
  UtxoEnv,
  UtxoPredFailure,
  UtxoStateDefect
}
import xyz.kd5ujc.scarab.ledger.era.shelley.ShelleyTx
import xyz.kd5ujc.scarab.ledger.rules.{
  Counted,
  Globals,
  Judge,
  Judgment,
  PreConway,
  RuleT,
  ShelleyUtxo as FlatUtxo,
  StAnnTx as FlatStAnnTx,
  Sts,
  Tick,
  UtxoEnv as FlatUtxoEnv,
  contramap,
  focus
}
import xyz.kd5ujc.scarab.ledger.state.{
  Allegra,
  CertState,
  Coin,
  EraTag,
  FlatView,
  GovState as StateGovState,
  Mary,
  NewEpochState,
  Shelley,
  ShelleyBasedEra,
  ShelleyCertState,
  ShelleyGovState as StoredShelleyGovState,
  SlotNo,
  UTxOState,
  UtxoTables
}
import xyz.kd5ujc.scarab.node.NodeSetup
import xyz.kd5ujc.scarab.node.mempool.{LocalSubmission, Rejection}
import xyz.kd5ujc.scarab.node.ntc.ReferenceRefusalSuite
import xyz.kd5ujc.scarab.node.ntc.ReferenceRefusalSuite.{Family, RefusalEra}
import xyz.kd5ujc.scarab.protocol.{Era as ProtocolEra, ReferenceBuild, StateLayout}
import xyz.kd5ujc.scarab.storage.haskell.state.{HaskellState, UtxoCodecs}

/** Shelley's UTXO (`ShelleyUtxo.utxoInductive`, cardano-ledger f649f975
  * `Shelley/Rules/Utxo.hs:336-408`) and Allegra's, which Mary runs (`AllegraUtxo.utxoTransition`,
  * `Allegra/Rules/Utxo.hs:148-226`), on the era types whole: their predicates in the reference's
  * order with PPUP between them, the change of the UTxO state, and their failure families with the
  * injections of each build, held to the flat UTXO (`ShelleyUtxo.sts` at the era, with PPUP under
  * it) and to the reference's recorded refusals. Both rules run two levels below the root, where a
  * submitted transaction's UTXO runs (LEDGER, UTXOW, UTXO), so the failures are in the order the
  * reference reports them ([[underLedger]]):
  *
  *   - the era's cases of the refusal corpora (`<era>-families`, `<era>-bootstrap-attributes`) with
  *     their states, under each reference build and both validation policies: the same verdict, the
  *     same failures whole and in order, and the same state after (the UTxO set and its totals,
  *     deposits, fees, instant stake, governance state); under 11.1 with every check, the
  *     reference's refusal byte for byte where UTXO or PPUP alone refused;
  *   - those cases with the parameters, the network and the UTxO set moved so that each predicate
  *     refuses alone, and all at once, under each build and policy, the same both ways;
  *   - crafted bodies for the predicates of the body (the time to live and the validity interval,
  *     an empty input set, a withdrawal on another network, Mary's outputs with assets);
  *   - `ValidateNone`: no predicate checked, the state changed as when checked.
  */
abstract class PreAlonzoUtxoSuite[E <: EraTag, Ev](
    refusalEra: RefusalEra,
    protocolEra: ProtocolEra,
    eraName: String
)(using
    sbe: ShelleyBasedEra[E],
    pre: PreConway[E],
    record: ShelleyGovStateRecord[E],
    govOf: StateGovState[E] =:= StoredShelleyGovState,
    certOf: CertState[E] =:= ShelleyCertState
) extends FunSuite:
  import PreAlonzoUtxoSuite.*

  protected type Rec = UtxoPredFailure[E]
  protected type Events = Chain[Ev]
  protected type Defect = Either[UtxoStateDefect, LedgerDefect]
  protected type S = (UTxOState[E], ShelleyGovState[E], Events)
  protected type F[A] = RuleT[Rec, Defect, S, A]

  // ---- what differs by era

  /** The era's transaction of `parts`. */
  protected def decode(parts: Block.Transaction): Either[EraTxError, Tx[TxLevel.Top, E]]

  /** The era's injection of Shelley's failures under `build`. */
  protected def injectShelley(build: ReferenceBuild): InjectShelleyUtxoFailure[E]

  /** The era's UTXO on `tx`. */
  protected def eraRule(env: UtxoEnv[E], tx: Tx[TxLevel.Top, E], context: UtxoContext[E])(using
      Judge[F, Rec]
  ): F[Unit]

  /** An era failure of UTXO as the flat failure it projects to. */
  protected def project(f: Rec): UtxoFailure

  /** What an event of the era's UTXO tells. */
  protected def told(e: Ev): Told

  // ---- the capabilities of the era rule's judgment

  protected object Caps:
    import RuleT.given
    given Stateful[F, UTxOState[E]] =
      summon[Stateful[F, S]].focus(Lens[S, UTxOState[E]](_._1)(u => s => (u, s._2, s._3)))
    given Stateful[F, ShelleyGovState[E]] =
      summon[Stateful[F, S]].focus(Lens[S, ShelleyGovState[E]](_._2)(g => s => (s._1, g, s._3)))
    given Tell[F, Events] = new Tell[F, Events]:
      val functor: Functor[F] = summon[Monad[F]]
      def tell(l: Events): F[Unit] = summon[Stateful[F, S]].modify((u, g, e) => (u, g, e ++ l))
    given Raise[F, UtxoStateDefect] = summon[Raise[F, Defect]].contramap(Left(_))
    given Raise[F, LedgerDefect] = summon[Raise[F, Defect]].contramap(Right(_))

  // ---- a transaction both ways, with the state it is judged on

  /** A transaction both ways, with the state and parameters it is judged on. */
  final case class Judged(
      name: String,
      parts: Block.Transaction,
      flat: FlatTx,
      typed: Tx[TxLevel.Top, E],
      known: Map[TxIn, FlatTxOut],
      pp: ProtocolParams,
      state: UTxOState[E],
      cert: ShelleyCertState,
      globals: Globals,
      slot: BigInt
  ):
    /** The flat rules' environment at `slot`, of the same geometry the era rules ask. */
    def ctx: TxEnv =
      val epoch = globals.epochOf(slot)
      TestLedger.env.copy(
        slot = slot,
        epoch = epoch,
        network = globals.networkId.wire,
        firstSlotNextEpoch = globals.firstSlot(epoch + 1),
        stabilityWindow = globals.stabilityWindow,
        updateQuorum = globals.quorum
      )

  /** `j` with its transaction's parts `parts`, read both ways. */
  protected def withParts(j: Judged, parts: Block.Transaction): Judged =
    j.copy(
      name = s"${j.name} edited",
      parts = parts,
      flat = right(s"${j.name} flat")(FlatTx.fromBlock(parts, protocolEra)),
      typed = right(s"${j.name} typed")(decode(parts))
    )

  /** `j` with its body's fields edited by `f`. UTXO reads no witness, so a body its witnesses no
    * longer sign still tells the rules apart.
    */
  protected def withBody(j: Judged)(f: Vector[(Node, Node)] => Vector[(Node, Node)]): Judged =
    val body = right("body")(Cbor.decode(j.parts.body)).value match
      case CborValue.Map(fields) =>
        right("re-encode")(Cbor.encode(CborValue.Map(f(fields)), Cbor.Limits.Unbounded))
      case other => fail(s"a body that is not a map: $other")
    withParts(j, j.parts.copy(body = body))

  /** `j` with the UTxO set `known`, which both rules read. */
  protected def withKnown(j: Judged, known: Map[TxIn, FlatTxOut]): Judged =
    j.copy(
      known = known,
      state = j.state.copy[E](utxo = UtxoTables(Utxo.fromMap(known)))
    )

  protected def withParams(j: Judged)(f: ProtocolParams => ProtocolParams): Judged =
    val pp = f(j.pp)
    val gov = govOf(j.state.gov)
    j.copy(pp = pp, state = j.state.copy[E](gov = govOf.flip(gov.copy(curPParams = pp))))

  protected def onMainnet(j: Judged): Judged =
    j.copy(globals =
      j.globals.copy(ledger =
        j.globals.ledger.copy(network = xyz.kd5ujc.scarab.ledger.state.Network.Mainnet)
      )
    )

  // ---- the era rule, two levels down, in one judgment

  private def paramsOf(j: Judged): PParams[E] =
    right(s"${j.name} parameters")(record.pparams(j.pp))

  private def contextOf(
      j: Judged,
      validation: TxEnv.Validation,
      build: ReferenceBuild
  ): UtxoContext[E] =
    UtxoContext[E](
      j.globals.networkId,
      j.globals.systemStart,
      BabbageRecorded.covering(j.globals),
      validation,
      injectShelley(build),
      LanguageViews.direct[E]
    )

  private def eraRun(
      j: Judged,
      validation: TxEnv.Validation,
      build: ReferenceBuild,
      checked: Boolean
  ): Either[Defect, Either[NonEmptyChain[Rec], S]] =
    import RuleT.given
    val gov = right(s"${j.name} governance state")(
      ShelleyGovStateRecord.fromStored[E](govOf(j.state.gov))
    )
    val env = UtxoEnv[E](j.slot, paramsOf(j), certOf.flip(j.cert))
    val context = contextOf(j, validation, build)
    val program =
      if checked then underLedger[F, Rec](eraRule(env, j.typed, context))
      else
        given Judge[F, Rec] = Judge.validateNone[F, Rec]
        underLedger[F, Rec](eraRule(env, j.typed, context))
    Judgment
      .judge(program, RuleT.Policy.Accumulate)(j.globals, (j.state, gov, Chain.empty))
      .map(_.map(_._1))

  // ---- the flat rule, two levels down

  private type G = RuleT.Judged[PredicateFailure, LedgerFailure, Counted[UTxOState[E]]]

  private def flatRun(
      j: Judged,
      validation: TxEnv.Validation,
      build: ReferenceBuild
  ): RuleT.Outcome[PredicateFailure, LedgerFailure, Counted[UTxOState[E]], Unit] =
    import RuleT.given
    val ctx = j.ctx.copy(validation = validation, referenceBuild = build)
    underLedger[G, PredicateFailure](
      FlatUtxo
        .sts[E]
        .transition[G](FlatUtxoEnv(ctx, j.pp, j.cert), FlatStAnnTx(j.flat, Utxo(j.known)))
    )
      .judge(RuleT.Policy.Accumulate, j.globals, Counted(j.state, PlutusStats.zero))

  // ---- one judgment of UTXO both ways

  /** What a judgment came to: its failures in order, or the state after. */
  protected enum Outcome:
    case Refused(failures: List[UtxoFailure])
    case Accepted(state: UTxOState[E])

  /** A flat failure of UTXO as the era's failure projects: Allegra's outputs too big carry no
    * sizes, so the flat sizes are dropped.
    */
  private def seen(u: UtxoFailure): UtxoFailure = u match
    case UtxoFailure.OutputTooBig(outs) =>
      UtxoFailure.OutputTooBig(outs.map((_, _, o) => (0, 0, o)))
    case other => other

  private def flatOutcome(
      j: Judged,
      validation: TxEnv.Validation,
      build: ReferenceBuild
  ): Outcome =
    flatRun(j, validation, build) match
      case RuleT.Outcome.Refused(failures) =>
        Outcome.Refused(failures.toList.map {
          case PredicateFailure.Utxow(UtxowFailure.Utxo(u)) => seen(u)
          case other => fail(s"${j.name}: not a failure of UTXO: $other")
        })
      case RuleT.Outcome.Passed(after, _) => Outcome.Accepted(after.state)
      case other                          => fail(s"${j.name}: flat defect $other")

  protected def eraJudgment(
      j: Judged,
      validation: TxEnv.Validation,
      build: ReferenceBuild,
      checked: Boolean = true
  ): Either[NonEmptyChain[Rec], S] =
    eraRun(j, validation, build, checked) match
      case Left(defect)  => fail(s"${j.name}: era defect $defect")
      case Right(judged) => judged

  protected def eraOutcome(
      j: Judged,
      validation: TxEnv.Validation,
      build: ReferenceBuild,
      checked: Boolean = true
  ): Outcome =
    eraJudgment(j, validation, build, checked) match
      case Left(failures) => Outcome.Refused(failures.toList.map(f => seen(project(f))))
      case Right((after, gov, events)) =>
        // UTXO leaves the stored governance state as it was; PPUP's record is written back over it
        assertEquals(after.gov, j.state.gov, s"${j.name}: the stored governance state")
        // the events: the change of the deposits by the body's id, and the outputs spent and made
        val tells = events.toList.map(told)
        assertEquals(
          tells.collect { case Told.Deposits(id, c) => (id, c.value) },
          List((j.flat.body.id, after.deposited.value - j.state.deposited.value)),
          s"${j.name}: the deposits told"
        )
        tells.collect { case Told.Diff(consumed, created) => (consumed, created) } match
          case List((consumed, created)) =>
            assertEquals(
              consumed.toSet,
              j.flat.body.inputs.filter(j.known.contains).toSet,
              s"${j.name}: spent"
            )
            assertEquals(created.size, j.flat.body.outputs.size, s"${j.name}: created")
          case other => fail(s"${j.name}: not one diff told: $other")
        Outcome.Accepted(
          after.copy[E](gov =
            govOf.flip(ShelleyGovStateRecord.toStored[E](gov, govOf(j.state.gov), j.globals.quorum))
          )
        )

  /** The two outcomes, compared whole: the state field by field, so that a difference names its
    * field.
    */
  protected def same(
      j: Judged,
      validation: TxEnv.Validation,
      build: ReferenceBuild
  ): Outcome =
    val flat = flatOutcome(j, validation, build)
    val era = eraOutcome(j, validation, build)
    (flat, era) match
      case (Outcome.Accepted(f), Outcome.Accepted(e)) =>
        val (eu, fu) = (e.utxo.utxo, f.utxo.utxo)
        assertEquals(eu.toMap, fu.toMap, s"${j.name}: UTxO")
        assertEquals(
          (eu.coin, eu.count, eu.stake, eu.ptrStake),
          (fu.coin, fu.count, fu.stake, fu.ptrStake),
          s"${j.name}: UTxO totals"
        )
        assertEquals(eu, fu, s"${j.name}: UTxO record")
        assertEquals(e.deposited, f.deposited, s"${j.name}: deposits")
        assertEquals(e.fees, f.fees, s"${j.name}: fees")
        assertEquals(e.instantStake, f.instantStake, s"${j.name}: instant stake")
        assertEquals(e.gov, f.gov, s"${j.name}: governance state")
        assertEquals(e.donation, f.donation, s"${j.name}: donation")
      case _ => assertEquals(era, flat, s"${j.name} ($validation, $build)")
    era

  protected val builds: Vector[ReferenceBuild] = ReferenceBuild.values.toVector
  protected val policies: Vector[TxEnv.Validation] =
    Vector(TxEnv.Validation.All, TxEnv.Validation.NonStatic)

  /** [[same]] under every build and both policies, each outcome with its build and policy. */
  protected def everyOutcome(j: Judged): Vector[((ReferenceBuild, TxEnv.Validation), Outcome)] =
    for
      build <- builds
      validation <- policies
    yield (build, validation) -> same(j, validation, build)

  /** [[same]] under every build and both policies, every policy's outcome the same (Shelley's and
    * Allegra's UTXO run every test with `runTest`); the outcome under each build.
    */
  protected def everyWay(j: Judged): Map[ReferenceBuild, Outcome] =
    everyOutcome(j)
      .groupMap(_._1._1)((p, o) => p._2 -> o)
      .map { (build, os) =>
        assertEquals(os.map(_._2).distinct.size, 1, s"${j.name} $build: the policies differ")
        build -> os.head._2
      }

  /** The names of the failures, in their order. */
  protected def names(o: Outcome): List[String] = o match
    case Outcome.Refused(fs) => fs.map(_.productPrefix)
    case Outcome.Accepted(_) => Nil

  /** The names under 11.1, the same under every build. */
  protected def namesEveryBuild(j: Judged): List[String] =
    val os = everyWay(j)
    assertEquals(os.values.map(names).toSet.size, 1, s"${j.name}: the builds differ")
    names(os(ReferenceBuild.Release11_1))

  // ---- the recorded cases

  /** A recorded case: its judgment both ways, the reference's reason and its failures' rules. */
  final case class Recorded(judged: Judged, reason: Bytes, families: Vector[Family])

  protected lazy val recorded: Vector[Recorded] =
    val loaded = right("the refusal corpus")(
      ReferenceRefusalSuite.load(Path.of("fixtures/reference/refusals"))
    )
    loaded.corpora.filter(_.era == refusalEra).flatMap { c =>
      val setup = right(s"${c.path} genesis")(
        NodeSetup.fromFiles(c.build)(name => c.genesis.get(name).map(_.toArray))
      )
      val globals = Globals(setup.globals, setup.geometry)
      val codecs = right(s"${c.path} layout")(ReferenceRefusalSuite.stateCodecs(c.build))
      c.cases.map { rc =>
        val what = s"${c.path}/${rc.label}"
        val nes = right(s"$what state")(
          codecs.newEpochState[E].decodeBytes(c.states(rc.state), HaskellState.limits)
        )
        val known = right(s"$what UTxO")(UtxoCodecs.utxo.decodeBytes(c.utxos(rc.utxo)))
        val funded = NewEpochState
          .ledger[E]
          .modify(ls => ls.copy[E](utxo = ls.utxo.copy(utxo = UtxoTables(Utxo.fromMap(known)))))(
            nes
          )
        val slot = rc.tipSlot + 1
        val ticked = right(s"$what tick")(
          Sts(Tick.sts[E])(globals, (), funded, right("slot")(SlotNo.fromBigInt(slot)))
        )
        val ls = ticked.es.ls
        val bytes = right(s"$what item")(LocalSubmission.unwrap(rc.item)).raw
        val parts = right(s"$what parts")(
          FlatTx.envelopeParts(right(s"$what CBOR")(Cbor.decode(bytes)), protocolEra)
        )
        Recorded(
          Judged(
            what,
            parts,
            right(s"$what flat")(FlatTx.fromBlock(parts, protocolEra)),
            right(s"$what typed")(decode(parts)),
            known,
            govOf(ls.utxo.gov).curPParams,
            ls.utxo,
            certOf(ls.cert),
            globals,
            slot
          ),
          rc.reason,
          rc.families
        )
      }
    }

  /** The recorded case named `label`. */
  protected def recordedNamed(label: String): Judged =
    recorded
      .map(_.judged)
      .find(_.name.endsWith(s"/$label"))
      .getOrElse(fail(s"no recorded case $label"))

  /** A recorded case UTXO accepts: a payment whose only fault is a missing witness. */
  protected def payment: Judged = recordedNamed("missing-witness")

  // ---- the reference's encoding of a refusal

  /** An era failure as the flat failure the node's refusal encoder writes. */
  private def flatOf(f: Rec): PredicateFailure = PredicateFailure.utxo(project(f))

  private def refusalItem(j: Judged): Either[LocalSubmission.NoReply, Bytes] =
    eraJudgment(j, TxEnv.Validation.All, ReferenceBuild.Release11_1) match
      case Left(failures) =>
        LocalSubmission.reasonItem(
          Rejection.Ledger(LedgerFailure.Rejected(j.flat.body.id, failures.map(flatOf))),
          Some(protocolEra)
        )
      case Right(_) => fail(s"${j.name}: not refused")

  // ---- the tests

  test(
    s"$eraName: the refusal corpora's cases, the flat UTXO's judgment and state, and the reference's bytes"
  ) {
    assertEquals(recorded.size, 8)
    val outcomes = recorded.map(r => r -> everyWay(r.judged))
    // under 11.1, as the corpora were recorded: UTXO or PPUP refuses the three cases whose failures
    // are theirs alone, and the stake key registered again, whose deposit is not paid; the others it
    // accepts, the rules after it refusing them
    val refused = outcomes.collect {
      case (r, os) if names(os(ReferenceBuild.Release11_1)).nonEmpty =>
        r.judged.name.split('/').last
    }
    assertEquals(
      refused.toSet,
      Set(
        "fee-too-small",
        "deleg-stake-key-registered",
        "ppup-non-genesis-proposer",
        "utxo-bootstrap-attributes-too-big"
      )
    )
    // those refused by UTXO or PPUP alone: the era rule's failures under 11.1 with every check are
    // the reference's, byte for byte
    val alone = recorded.filter(r => r.families.forall(f => f == Family.UTXO || f == Family.PPUP))
    assertEquals(alone.size, 3)
    alone.foreach(r => assertEquals(refusalItem(r.judged), Right(r.reason), r.judged.name))
  }

  test(s"$eraName: each predicate of the parameters, the UTxO set and the network on its own") {
    val base = payment
    assertEquals(namesEveryBuild(base), Nil)
    assertEquals(
      namesEveryBuild(withParams(base)(_.copy(minFeeA = BigInt(10).pow(9)))),
      List("FeeTooSmall")
    )
    assertEquals(
      namesEveryBuild(withParams(base)(_.copy(minUTxOValue = BigInt(10).pow(15)))),
      List("OutputTooSmall")
    )
    assertEquals(namesEveryBuild(withParams(base)(_.copy(maxTxSize = 1))), List("MaxTxSize"))
    assertEquals(namesEveryBuild(onMainnet(base)), List("WrongNetwork"))
    // an input the set does not hold: what it held is no longer consumed
    val spent = base.flat.body.inputs.head
    assertEquals(
      namesEveryBuild(withKnown(base, base.known - spent)),
      List("BadInputs", "ValueNotConserved").reverse
    )
  }

  test(s"$eraName: every predicate at once, PPUP's place among them, in the reference's order") {
    val ppup = recordedNamed("ppup-non-genesis-proposer")
    val spent = ppup.flat.body.inputs.head
    val j = onMainnet(
      withParams(withKnown(ppup, ppup.known - spent))(
        _.copy(minFeeA = BigInt(10).pow(9), minUTxOValue = BigInt(10).pow(15), maxTxSize = 1)
      )
    )
    val os = everyWay(j)
    val ppupNames = names(everyWay(ppup)(ReferenceBuild.Release11_1))
    assert(ppupNames.nonEmpty && ppupNames.forall(_ == "Update"), ppupNames.toString)
    // before PPUP: the fee, the inputs, the network, the value; PPUP's; after it: the outputs, the
    // size. At LEDGER's depth the reference reports UTXO's failures last first, and PPUP's, one
    // level further down, in their order where PPUP's run sits among them
    val before = List("FeeTooSmall", "BadInputs", "WrongNetwork", "ValueNotConserved")
    val after = List("OutputTooSmall", "MaxTxSize")
    os.foreach((build, o) =>
      assertEquals(names(o), after.reverse ++ ppupNames ++ before.reverse, s"$build")
    )
  }

  test(s"$eraName: ValidateNone checks no predicate and changes the state as when checked") {
    val base = payment
    val refused = withParams(base)(_.copy(minFeeA = BigInt(10).pow(9)))
    for build <- builds; validation <- policies do
      val checked = eraOutcome(base, validation, build)
      assertEquals(
        eraOutcome(refused, validation, build, checked = false),
        checked match
          case Outcome.Accepted(s) =>
            Outcome.Accepted(s.copy[E](gov = refused.state.gov))
          case other => fail(s"not accepted: $other")
        ,
        s"$build $validation"
      )
  }

  test(
    s"$eraName: every recorded case under every combination of five changes, the same both ways"
  ) {
    // the fee's coefficient, the least lovelace, the size limit, the network and the first input
    // held or not: 32 combinations of each case, each under every build and both policies
    val changes: Vector[Judged => Judged] = Vector(
      withParams(_)(_.copy(minFeeA = BigInt(10).pow(9))),
      withParams(_)(_.copy(minUTxOValue = BigInt(10).pow(15))),
      withParams(_)(_.copy(maxTxSize = 1)),
      onMainnet,
      j => withKnown(j, j.known - j.flat.body.inputs.head)
    )
    val judged = for
      r <- recorded
      mask <- 0 until (1 << changes.size)
    yield changes.zipWithIndex.foldLeft(r.judged) { case (j, (change, i)) =>
      if (mask & (1 << i)) != 0 then change(j) else j
    }
    val outcomes = judged.flatMap(everyOutcome(_).map(_._2))
    assertEquals(outcomes.size, recorded.size * 32 * builds.size * policies.size)
    assert(outcomes.exists { case Outcome.Accepted(_) => true; case _ => false })
  }

object PreAlonzoUtxoSuite extends munit.Assertions:
  def right[X, A](what: String)(e: Either[X, A]): A =
    e.fold(x => fail(s"$what: $x"), identity)

  /** What an event of UTXO tells, whatever its era's type. */
  enum Told:
    case Deposits(txBodyHash: Bytes, change: Coin)
    case Diff(consumed: Set[TxIn], created: Set[TxIn])
    case Update

  /** `fa` two levels below the root, where a submitted transaction's UTXO runs: the mempool applies
    * LEDGER (`applyShelleyTx`, `Shelley/API/Mempool.hs:245-254`, cardano-ledger f649f975), whose
    * UTXOW runs UTXO. At that even depth the reference reports UTXO's failures in the reverse of
    * their order and PPUP's in theirs (`Judgment.flatten`).
    */
  def underLedger[M[_], R](fa: M[Unit])(using judge: Judge[M, R]): M[Unit] =
    judge.nest(judge.nest(fa))

  def mismatch[A, B](m: Mismatch[?, A])(f: A => B): xyz.kd5ujc.scarab.ledger.Mismatch[B] =
    xyz.kd5ujc.scarab.ledger.Mismatch(f(m.supplied), f(m.expected))

  def rewardAccount(a: xyz.kd5ujc.scarab.ledger.state.AccountAddress): RewardAccount =
    RewardAccount(a.networkId.wire, FlatView.credBack(a.id.credential))

  /** PPUP's failure as the flat failure, whose projection it is. */
  def flatPpupOf[E <: EraTag](f: ShelleyPpupPredFailure[E]): PpupFailure = f match
    case ShelleyPpupPredFailure.NonGenesisUpdatePPUP(m) =>
      PpupFailure.NonGenesisUpdate(
        xyz.kd5ujc.scarab.ledger.Mismatch(m.supplied.map(_.bytes), m.expected.map(_.bytes))
      )
    case ShelleyPpupPredFailure.PPUpdateWrongEpoch(c, e, vp) =>
      PpupFailure.PPUpdateWrongEpoch(c.toBigInt, e.toBigInt, vp)
    case ShelleyPpupPredFailure.PVCannotFollowPPUP(pv) =>
      PpupFailure.PVCannotFollow(BigInt(pv.pvMajor.value), pv.pvMinor.value)

  /** Shelley's failure as the flat one, its outputs and values in their stored forms. */
  def flatShelleyOf[E <: EraTag](f: ShelleyUtxoPredFailure[E])(
      ppup: PpupPredFailure[E] => PpupFailure
  )(using s: StoredTxOut[E]): UtxoFailure = f match
    case ShelleyUtxoPredFailure.BadInputsUTxO(ins) =>
      UtxoFailure.BadInputs(ins.toSortedSet.unsorted)
    case ShelleyUtxoPredFailure.ExpiredUTxO(m)   => UtxoFailure.ExpiredUTxO(mismatch(m)(identity))
    case ShelleyUtxoPredFailure.MaxTxSizeUTxO(m) => UtxoFailure.MaxTxSize(mismatch(m)(identity))
    case ShelleyUtxoPredFailure.InputSetEmptyUTxO() => UtxoFailure.InputSetEmpty
    case ShelleyUtxoPredFailure.FeeTooSmallUTxO(m)  => UtxoFailure.FeeTooSmall(mismatch(m)(_.value))
    case ShelleyUtxoPredFailure.ValueNotConservedUTxO(m) =>
      UtxoFailure.ValueNotConserved(mismatch(m)(s.storedValue))
    case ShelleyUtxoPredFailure.WrongNetwork(n, as) =>
      UtxoFailure.WrongNetwork(n.wire, as.toSortedSet.unsorted.map(_.raw))
    case ShelleyUtxoPredFailure.WrongNetworkWithdrawal(n, as) =>
      UtxoFailure.WrongNetworkWithdrawal(n.wire, as.toSortedSet.unsorted.map(rewardAccount))
    case ShelleyUtxoPredFailure.OutputTooSmallUTxO(outs) =>
      UtxoFailure.OutputTooSmall(outs.toList.toVector.map(s.toStored))
    case ShelleyUtxoPredFailure.UpdateFailure(p) => UtxoFailure.Update(ppup(p))
    case ShelleyUtxoPredFailure.OutputBootAddrAttrsTooBig(outs) =>
      UtxoFailure.OutputBootAddrAttrsTooBig(outs.toList.toVector.map(s.toStored))

  /** Allegra's failure as the flat one; its outputs too big with the sizes 0 and 0, which the
    * reference's does not carry.
    */
  def flatAllegraOf[E <: EraTag](f: AllegraUtxoPredFailure[E])(
      ppup: PpupPredFailure[E] => PpupFailure
  )(using s: StoredTxOut[E]): UtxoFailure = f match
    case AllegraUtxoPredFailure.BadInputsUTxO(ins) =>
      UtxoFailure.BadInputs(ins.toSortedSet.unsorted)
    case AllegraUtxoPredFailure.OutsideValidityIntervalUTxO(vi, slot) =>
      UtxoFailure.OutsideValidityInterval(vi.invalidBefore, vi.invalidHereafter, slot)
    case AllegraUtxoPredFailure.MaxTxSizeUTxO(m)    => UtxoFailure.MaxTxSize(mismatch(m)(identity))
    case AllegraUtxoPredFailure.InputSetEmptyUTxO() => UtxoFailure.InputSetEmpty
    case AllegraUtxoPredFailure.FeeTooSmallUTxO(m)  => UtxoFailure.FeeTooSmall(mismatch(m)(_.value))
    case AllegraUtxoPredFailure.ValueNotConservedUTxO(m) =>
      UtxoFailure.ValueNotConserved(mismatch(m)(s.storedValue))
    case AllegraUtxoPredFailure.WrongNetwork(n, as) =>
      UtxoFailure.WrongNetwork(n.wire, as.toSortedSet.unsorted.map(_.raw))
    case AllegraUtxoPredFailure.WrongNetworkWithdrawal(n, as) =>
      UtxoFailure.WrongNetworkWithdrawal(n.wire, as.toSortedSet.unsorted.map(rewardAccount))
    case AllegraUtxoPredFailure.OutputTooSmallUTxO(outs) =>
      UtxoFailure.OutputTooSmall(outs.toList.toVector.map(s.toStored))
    case AllegraUtxoPredFailure.UpdateFailure(p) => UtxoFailure.Update(ppup(p))
    case AllegraUtxoPredFailure.OutputBootAddrAttrsTooBig(outs) =>
      UtxoFailure.OutputBootAddrAttrsTooBig(outs.toList.toVector.map(s.toStored))
    case AllegraUtxoPredFailure.OutputTooBigUTxO(outs) =>
      UtxoFailure.OutputTooBig(outs.toList.toVector.map(o => (0, 0, s.toStored(o))))

  // ---- builders of bodies' fields

  def leaf(v: CborValue): Node = Node(v, Bytes.empty)
  def uint(n: BigInt): Node = leaf(CborValue.UInt(n))
  def key(k: Int): Node = uint(k)
  def isKey(k: Int)(n: Node): Boolean = n.value == CborValue.UInt(k)
  def put(k: Int, v: Node)(fields: Vector[(Node, Node)]): Vector[(Node, Node)] =
    fields.filterNot(f => isKey(k)(f._1)) :+ (key(k) -> v)
  def drop(k: Int)(fields: Vector[(Node, Node)]): Vector[(Node, Node)] =
    fields.filterNot(f => isKey(k)(f._1))

/** Shelley's UTXO ([[ShelleyUtxo.utxoInductive]]). */
class ShelleyEraUtxoSuite
    extends PreAlonzoUtxoSuite[Shelley, ShelleyUtxoEvent[Shelley]](
      RefusalEra.Shelley,
      ProtocolEra.Shelley,
      "Shelley"
    ):
  import PreAlonzoUtxoSuite.*

  protected def decode(parts: Block.Transaction): Either[EraTxError, Tx[TxLevel.Top, Shelley]] =
    ShelleyTx.decode(parts, StateLayout.Node11_1)
  protected def injectShelley(build: ReferenceBuild): InjectShelleyUtxoFailure[Shelley] =
    ShelleyUtxo.injectShelleyFailure(build)
  protected def eraRule(
      env: UtxoEnv[Shelley],
      tx: Tx[TxLevel.Top, Shelley],
      context: UtxoContext[Shelley]
  )(using Judge[F, Rec]): F[Unit] =
    import RuleT.given
    import Caps.given
    ShelleyUtxo.utxoInductive[F, Shelley](env, tx, context)
  protected def project(f: Rec): UtxoFailure = flatShelleyOf[Shelley](f)(flatPpupOf[Shelley])
  protected def told(e: ShelleyUtxoEvent[Shelley]): Told = e match
    case ShelleyUtxoEvent.TotalDeposits(id, c) => Told.Deposits(id, c)
    case ShelleyUtxoEvent.UpdateEvent(_)       => Told.Update
    case ShelleyUtxoEvent.TxUTxODiff(consumed, created) =>
      Told.Diff(consumed.unUTxO.keySet, created.unUTxO.keySet)

  test("Shelley: the time to live: the slot itself passes, the slot after refuses") {
    val base = payment
    assertEquals(namesEveryBuild(withBody(base)(put(3, uint(base.slot)))), Nil)
    assertEquals(
      namesEveryBuild(withBody(base)(put(3, uint(base.slot - 1)))),
      List("ExpiredUTxO")
    )
  }

/** Allegra's UTXO ([[AllegraUtxo.utxoTransition]]). */
class AllegraEraUtxoSuite
    extends PreAlonzoUtxoSuite[Allegra, AllegraUtxoEvent[Allegra]](
      RefusalEra.Allegra,
      ProtocolEra.Allegra,
      "Allegra"
    ):
  import PreAlonzoUtxoSuite.*

  protected def decode(parts: Block.Transaction): Either[EraTxError, Tx[TxLevel.Top, Allegra]] =
    AllegraTx.decode(parts, StateLayout.Node11_1)
  protected def injectShelley(build: ReferenceBuild): InjectShelleyUtxoFailure[Allegra] =
    AllegraUtxo.injectShelleyFailure(build)
  protected def eraRule(
      env: UtxoEnv[Allegra],
      tx: Tx[TxLevel.Top, Allegra],
      context: UtxoContext[Allegra]
  )(using Judge[F, Rec]): F[Unit] =
    import RuleT.given
    import Caps.given
    AllegraUtxo.utxoTransition[F, Allegra](env, tx, context)
  protected def project(f: Rec): UtxoFailure = flatAllegraOf[Allegra](f)(flatPpupOf[Allegra])
  protected def told(e: AllegraUtxoEvent[Allegra]): Told = e match
    case AllegraUtxoEvent.TotalDeposits(id, c) => Told.Deposits(id, c)
    case AllegraUtxoEvent.UpdateEvent(_)       => Told.Update
    case AllegraUtxoEvent.TxUTxODiff(consumed, created) =>
      Told.Diff(consumed.unUTxO.keySet, created.unUTxO.keySet)

  test("Allegra: the validity interval, from its start and before its end") {
    val base = payment
    val slot = base.slot
    assertEquals(namesEveryBuild(withBody(base)(put(8, uint(slot)))), Nil)
    assertEquals(
      namesEveryBuild(withBody(base)(put(8, uint(slot + 1)))),
      List("OutsideValidityInterval")
    )
    assertEquals(
      namesEveryBuild(withBody(base)(put(3, uint(slot)))),
      List("OutsideValidityInterval")
    )
    assertEquals(namesEveryBuild(withBody(base)(drop(3))), Nil)
  }

/** Mary's UTXO, which is Allegra's ([[AllegraUtxo.utxoTransition]]), with Mary's injections. */
class MaryEraUtxoSuite
    extends PreAlonzoUtxoSuite[Mary, AllegraUtxoEvent[Mary]](
      RefusalEra.Mary,
      ProtocolEra.Mary,
      "Mary"
    ):
  import PreAlonzoUtxoSuite.*

  protected def decode(parts: Block.Transaction): Either[EraTxError, Tx[TxLevel.Top, Mary]] =
    MaryTx.decode(parts, StateLayout.Node11_1)
  protected def injectShelley(build: ReferenceBuild): InjectShelleyUtxoFailure[Mary] =
    MaryUtxo.injectShelleyFailure(build)
  protected def eraRule(
      env: UtxoEnv[Mary],
      tx: Tx[TxLevel.Top, Mary],
      context: UtxoContext[Mary]
  )(using Judge[F, Rec]): F[Unit] =
    import RuleT.given
    import Caps.given
    AllegraUtxo.utxoTransition[F, Mary](env, tx, context)
  protected def project(f: Rec): UtxoFailure = flatAllegraOf[Mary](f)(flatPpupOf[Mary])
  protected def told(e: AllegraUtxoEvent[Mary]): Told = e match
    case AllegraUtxoEvent.TotalDeposits(id, c) => Told.Deposits(id, c)
    case AllegraUtxoEvent.UpdateEvent(_)       => Told.Update
    case AllegraUtxoEvent.TxUTxODiff(consumed, created) =>
      Told.Diff(consumed.unUTxO.keySet, created.unUTxO.keySet)

  /** An output to the first output's address of `coin` and, for each name, one unit of an asset of
    * one policy.
    */
  private def output(base: Judged, coin: BigInt, names: Vector[Bytes]): Node =
    val address = leaf(CborValue.ByteString(base.flat.body.outputs.head.address.raw))
    val value =
      if names.isEmpty then uint(coin)
      else
        val assets = leaf(CborValue.Map(names.map(n => leaf(CborValue.ByteString(n)) -> uint(1))))
        leaf(
          CborValue.Arr(
            Vector(
              uint(coin),
              leaf(
                CborValue.Map(
                  Vector(leaf(CborValue.ByteString(Bytes(Vector.fill(28)(3.toByte)))) -> assets)
                )
              )
            )
          )
        )
    leaf(CborValue.Arr(Vector(address, value)))

  /** An output to the first output's address of `coin` and one asset of one policy of quantity
    * `quantity`.
    */
  private def outputOf(base: Judged, coin: BigInt, quantity: BigInt): Node =
    val address = leaf(CborValue.ByteString(base.flat.body.outputs.head.address.raw))
    val policy = leaf(CborValue.ByteString(Bytes(Vector.fill(28)(3.toByte))))
    val assets = leaf(
      CborValue.Map(Vector(leaf(CborValue.ByteString(Bytes(Vector(1.toByte)))) -> uint(quantity)))
    )
    leaf(
      CborValue.Arr(
        Vector(
          address,
          leaf(CborValue.Arr(Vector(uint(coin), leaf(CborValue.Map(Vector(policy -> assets))))))
        )
      )
    )

  /** `base` with `out` added after its outputs. */
  private def withOutput(base: Judged, out: Node): Judged =
    withBody(base) { fields =>
      val outs = fields.find(f => isKey(1)(f._1)).map(_._2.value) match
        case Some(CborValue.Arr(os)) => os
        case other                   => fail(s"no outputs: $other")
      put(1, leaf(CborValue.Arr(outs :+ out)))(fields)
    }

  test("Mary: an output holding an asset is never too small; an ada-only one is") {
    // a least lovelace of 2, which every output of the case holds
    val base = withParams(payment)(_.copy(minUTxOValue = 2))
    assertEquals(namesEveryBuild(base), Nil)
    // one lovelace and an asset: pointwise not below the least (`pointwise (<)`), so not too small;
    // the asset comes from nowhere
    assertEquals(
      namesEveryBuild(withOutput(base, output(base, 1, Vector(Bytes(Vector(1.toByte)))))),
      List("ValueNotConserved")
    )
    // one lovelace alone: too small, after PPUP, so first at LEDGER's depth
    assertEquals(
      namesEveryBuild(withOutput(base, output(base, 1, Vector.empty))),
      List("ValueNotConserved", "OutputTooSmall").reverse
    )
  }

  test("Mary: an output whose value takes more than 4,000 bytes is too big") {
    val base = payment
    val names = (0 until 150).toVector.map(i => Bytes(Vector.fill(31)(7.toByte) :+ i.toByte))
    val big = withOutput(base, output(base, BigInt(10).pow(9), names))
    assertEquals(namesEveryBuild(big), List("ValueNotConserved", "OutputTooBig").reverse)
  }

  /** An output whose only asset has quantity zero. Before protocol 9 the reference's decoder prunes
    * zero quantities (`decodeWithPrunning`, `Mary/Value.hs:319-334`, cardano-ledger f649f975), so
    * the value is lovelace alone, and `pointwise (<)` against the least lovelace is the lovelace
    * below it (`Allegra/Rules/Utxo.hs:260-275`): one lovelace under a least of 2 is too small. The
    * era rule reads the value as the reference does, and so does the flat rule.
    */
  test("Mary: an output whose only asset has quantity zero is lovelace alone, so too small") {
    val base = withParams(payment)(_.copy(minUTxOValue = 2))
    // the flat rule agrees, under every build and both policies
    assertEquals(
      namesEveryBuild(withOutput(base, outputOf(base, 1, 0))),
      List("ValueNotConserved", "OutputTooSmall").reverse
    )
  }
