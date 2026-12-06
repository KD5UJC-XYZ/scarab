// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era

import cats.{Functor, Id, Monad}
import cats.data.{Chain, NonEmptyChain}
import cats.mtl.{Raise, Stateful, Tell}
import cats.syntax.all.*
import java.nio.file.{Files, Path}
import scala.jdk.CollectionConverters.*
import monocle.Lens
import munit.FunSuite
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, Node, Value as CborValue}
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.ledger.{
  Block,
  GenDelegPair,
  LedgerDefect,
  LedgerFailure,
  PlutusStats,
  PredicateFailure,
  ProtocolParams,
  TestLedger,
  Tx as FlatTx,
  TxEnv,
  TxIn,
  TxOut as FlatTxOut,
  Utxo,
  UtxoFailure,
  UtxowFailure,
  Verdicts
}
import xyz.kd5ujc.scarab.ledger.era.allegra.AllegraTx
import xyz.kd5ujc.scarab.ledger.era.mary.MaryTx
import xyz.kd5ujc.scarab.ledger.era.rules.{
  AllegraUtxo,
  AllegraUtxoEvent,
  AllegraUtxoPredFailure,
  EmbedUtxoInUtxow,
  InjectShelleyUtxoFailure,
  InjectUtxoFailure,
  InjectUtxowFailure,
  MaryUtxo,
  MirSigners,
  ShelleyPpupEvent,
  ShelleyPpupPredFailure,
  ShelleyUtxo,
  ShelleyUtxoEvent,
  ShelleyUtxoPredFailure,
  ShelleyUtxowEvent,
  ShelleyUtxowPredFailure,
  UtxoContext,
  UtxoEnv,
  UtxoEvent,
  UtxoPredFailure,
  UtxoStateDefect,
  StoredOutputs,
  UtxowRule
}
import xyz.kd5ujc.scarab.ledger.era.shelley.ShelleyTx
import xyz.kd5ujc.scarab.ledger.rules.{
  Counted,
  Globals,
  Judge,
  Judgment,
  PreConway,
  RuleT,
  ShelleyCertLens,
  ShelleyUtxow as FlatUtxow,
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
  EraTag,
  GovState as StateGovState,
  Mary,
  NewEpochState,
  Shelley,
  ShelleyBasedEra,
  ShelleyCertState,
  ShelleyGovState as StoredShelleyGovState,
  SlotNo,
  UTxOState,
  UtxoTables,
  Word64
}
import xyz.kd5ujc.scarab.consensus.state.{MirrorState, MirrorStep}
import xyz.kd5ujc.scarab.ledger.rules.EraNes
import xyz.kd5ujc.scarab.node.{MirrorSteps, NodeSetup}
import xyz.kd5ujc.scarab.node.mempool.{LocalSubmission, Rejection}
import xyz.kd5ujc.scarab.node.ntc.ReferenceRefusalSuite
import xyz.kd5ujc.scarab.node.ntc.ReferenceRefusalSuite.{Family, RefusalEra}
import xyz.kd5ujc.scarab.plutus.ScriptDecoder
import xyz.kd5ujc.scarab.protocol.{Era as ProtocolEra, ReferenceBuild, StateLayout}
import xyz.kd5ujc.scarab.storage.haskell.state.{HaskellState, UtxoCodecs}

/** Shelley's UTXOW (`ShelleyUtxow.transitionRulesUTXOW`, cardano-ledger f649f975
  * `Shelley/Rules/Utxow.hs:270-326`) for Shelley, Allegra and Mary on the era types whole, each era
  * running its own UTXO (Shelley's `utxoInductive`, Allegra's `utxoTransition`, which Mary runs)
  * through its `UtxowRule`: the predicates in the reference's order, the MIR quorum among them,
  * Shelley's failure family with each era's injections and the embedding of UTXO, held to the flat
  * UTXOW (`ShelleyUtxow.sts` at the era, with UTXO and PPUP under it) and to the reference's
  * recorded refusals. Both rules run one level below the root, where a submitted transaction's
  * UTXOW runs (LEDGER, UTXOW), under each reference build and both validation policies:
  *
  *   - the era's cases of the refusal corpora (`<era>-families`, `<era>-bootstrap-attributes`) with
  *     their states: the same verdict, the same failures whole and in order, and the same state
  *     after; under 11.1 with every check, the reference's refusal byte for byte where UTXOW, UTXO
  *     or PPUP alone refused;
  *   - those cases under every combination of four changes to the witnesses, the auxiliary data and
  *     the certificates, the same both ways;
  *   - crafted cases for each predicate alone: the signatures, a key witness and a bootstrap
  *     witness that do not verify, the missing and the extraneous scripts, native scripts that do
  *     not hold (Shelley's MultiSig, Allegra's and Mary's Timelock with its validity interval), the
  *     auxiliary data, and the MIR quorum, short and met, at protocol versions 2 to 4;
  *   - the injections into the era's failure and the embedding of UTXO's failures and events.
  */
abstract class PreAlonzoUtxowSuite[E <: EraTag](
    refusalEra: RefusalEra,
    protocolEra: ProtocolEra,
    eraName: String
)(using
    sbe: ShelleyBasedEra[E],
    pre: PreConway[E],
    record: ShelleyGovStateRecord[E],
    govOf: StateGovState[E] =:= StoredShelleyGovState,
    certOf: CertState[E] =:= ShelleyCertState,
    mirOf: MirSigners[E] =:= Set[Bytes],
    utxowOf: xyz.kd5ujc.scarab.ledger.era.rules.UtxowPredFailure[E] =:= ShelleyUtxowPredFailure[E],
    storedOut: StoredTxOut[E]
) extends FunSuite
    with xyz.kd5ujc.scarab.ledger.FlatRulesRecorded:
  import PreAlonzoUtxowSuite.*

  protected def recordingName: String = s"pre-alonzo-utxow-${eraName.toLowerCase}.jsonl"
  import PreAlonzoUtxoSuite.{leaf, uint, put, isKey, right}

  protected type Rec = ShelleyUtxowPredFailure[E]
  protected type Events = Chain[ShelleyUtxowEvent[E]]
  protected type Defect = Either[UtxoStateDefect, LedgerDefect]
  protected type S = (UTxOState[E], ShelleyGovState[E], Events)
  protected type F[A] = RuleT[Rec, Defect, S, A]

  // ---- what differs by era

  /** The era's transaction of `parts`. */
  protected def decode(parts: Block.Transaction): Either[EraTxError, Tx[TxLevel.Top, E]]

  /** The era's injection of Shelley's UTXO failures under `build`. */
  protected def injectShelley(build: ReferenceBuild): InjectShelleyUtxoFailure[E]

  /** The era's UTXOW (its `UtxowRule`) on `tx`. */
  protected def eraRule(
      env: UtxoEnv[E],
      tx: Tx[TxLevel.Top, E],
      context: UtxoContext[E],
      verdicts: Verdicts,
      decoder: ScriptDecoder[Id]
  )(using Judge[F, Rec], StoredOutputs[F, E]): F[Unit]

  /** An era failure of UTXO as the flat failure it projects to. */
  protected def projectUtxo(f: UtxoPredFailure[E]): UtxoFailure

  /** What an event of the era's UTXO tells. */
  protected def told(e: UtxoEvent[E]): Told

  /** A native script that never holds, and one that always holds, in the era's encoding. */
  protected val never: Node = leaf(
    CborValue.Arr(Vector(uint(2), leaf(CborValue.Arr(Vector.empty))))
  )
  protected val always: Node =
    leaf(CborValue.Arr(Vector(uint(1), leaf(CborValue.Arr(Vector.empty)))))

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

    /** Each stored output read where it is asked for. */
    def direct: StoredOutputs[F, E] = StoredOutputs.direct[F, E]

  // ---- a transaction both ways, with the state it is judged on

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

  /** `j` with its transaction's body edited by `body`, its witnesses by `wits` and its auxiliary
    * data by `aux`, read both ways.
    */
  protected def withTx(j: Judged)(
      body: Vector[(Node, Node)] => Vector[(Node, Node)] = identity,
      wits: Vector[(Node, Node)] => Vector[(Node, Node)] = identity,
      aux: Option[Bytes] => Option[Bytes] = identity
  ): Judged =
    def edited(bytes: Bytes, f: Vector[(Node, Node)] => Vector[(Node, Node)]): Bytes =
      right("decode")(Cbor.decode(bytes)).value match
        case CborValue.Map(fields) =>
          right("re-encode")(Cbor.encode(CborValue.Map(f(fields)), Cbor.Limits.Unbounded))
        case other => fail(s"not a map: $other")
    val parts = j.parts.copy(
      body = edited(j.parts.body, body),
      witnesses = edited(j.parts.witnesses, wits),
      auxiliaryData = aux(j.parts.auxiliaryData)
    )
    j.copy(
      name = s"${j.name} edited",
      parts = parts,
      flat = right(s"${j.name} flat")(FlatTx.fromBlock(parts, protocolEra)),
      typed = right(s"${j.name} typed")(decode(parts))
    )

  protected def withParams(j: Judged)(f: ProtocolParams => ProtocolParams): Judged =
    val pp = f(j.pp)
    val gov = govOf(j.state.gov)
    j.copy(pp = pp, state = j.state.copy[E](gov = govOf.flip(gov.copy(curPParams = pp))))

  protected def withQuorum(j: Judged, q: Word64): Judged =
    j.copy(globals = j.globals.copy(ledger = j.globals.ledger.copy(updateQuorum = q)))

  protected def withCert(j: Judged)(f: ShelleyCertState => ShelleyCertState): Judged =
    j.copy(cert = f(j.cert))

  // ---- the era rule, one level down, in one judgment

  private def contextOf(j: Judged, validation: TxEnv.Validation, build: ReferenceBuild) =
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
      build: ReferenceBuild
  ): Either[Defect, Either[NonEmptyChain[Rec], S]] =
    import RuleT.given
    val gov = right(s"${j.name} governance state")(
      ShelleyGovStateRecord.fromStored[E](govOf(j.state.gov))
    )
    val env =
      UtxoEnv[E](j.slot, right(s"${j.name} parameters")(record.pparams(j.pp)), certOf.flip(j.cert))
    val judge = summon[Judge[F, Rec]]
    Judgment
      .judge(
        judge.nest(
          eraRule(env, j.typed, contextOf(j, validation, build), j.ctx.verdicts, j.ctx.decoder)(
            using
            judge,
            Caps.direct
          )
        ),
        RuleT.Policy.Accumulate
      )(j.globals, (j.state, gov, Chain.empty))
      .map(_.map(_._1))

  // ---- the flat rule, one level down

  private type G = RuleT.Judged[PredicateFailure, LedgerFailure, Counted[UTxOState[E]]]

  private def flatRun(
      j: Judged,
      validation: TxEnv.Validation,
      build: ReferenceBuild
  ): RuleT.Outcome[PredicateFailure, LedgerFailure, Counted[UTxOState[E]], Unit] =
    import RuleT.given
    val ctx = j.ctx.copy(validation = validation, referenceBuild = build)
    summon[Judge[G, PredicateFailure]]
      .nest(
        FlatUtxow
          .sts[E]
          .transition[G](FlatUtxoEnv(ctx, j.pp, j.cert), FlatStAnnTx(j.flat, Utxo(j.known)))
      )
      .judge(RuleT.Policy.Accumulate, j.globals, Counted(j.state, PlutusStats.zero))

  // ---- one judgment of UTXOW both ways

  protected enum Outcome:
    case Refused(failures: List[WSeen])
    case Accepted(state: UTxOState[E])

  /** UTXOW's own failures in `o`, by kind, in their order. */
  protected def own(o: Outcome): List[OwnKind] = o match
    case Outcome.Refused(fs) => fs.collect { case WSeen.Own(f) => kindOf(f) }
    case Outcome.Accepted(_) => Nil

  /** A flat failure of UTXO as the era's failure projects: Allegra's outputs too big carry no
    * sizes, so the flat sizes are dropped.
    */
  private def seen(u: UtxoFailure): UtxoFailure = u match
    case UtxoFailure.OutputTooBig(outs) =>
      UtxoFailure.OutputTooBig(outs.map((_, _, o) => (0, 0, o)))
    case other => other

  /** An era failure of UTXOW as the flat failure of UTXOW's own it projects to, or UTXO's. */
  protected def flatOf(f: Rec): Either[UtxoFailure, UtxowFailure] =
    shelleyOf[E](f).leftMap(projectUtxo)

  private def wseenOf(f: Rec): WSeen =
    flatOf(f).fold(u => WSeen.Utxo(seen(u)), WSeen.Own(_))

  private def flatWSeenOf(j: Judged)(f: PredicateFailure): WSeen = f match
    case PredicateFailure.Utxow(UtxowFailure.Utxo(u)) => WSeen.Utxo(seen(u))
    case PredicateFailure.Utxow(own)                  => WSeen.Own(own)
    case other => fail(s"${j.name}: not a failure of UTXOW: $other")

  private def flatOutcome(j: Judged, validation: TxEnv.Validation, build: ReferenceBuild): Outcome =
    flatRun(j, validation, build) match
      case RuleT.Outcome.Refused(failures) => Outcome.Refused(failures.toList.map(flatWSeenOf(j)))
      case RuleT.Outcome.Passed(after, _)  => Outcome.Accepted(after.state)
      case other                           => fail(s"${j.name}: flat defect $other")

  protected def eraJudgment(
      j: Judged,
      validation: TxEnv.Validation,
      build: ReferenceBuild
  ): Either[NonEmptyChain[Rec], S] =
    eraRun(j, validation, build) match
      case Left(defect)  => fail(s"${j.name}: era defect $defect")
      case Right(judged) => judged

  /** UTXO's events, out of UTXOW's. */
  protected def utxoEvents(events: Events): List[UtxoEvent[E]] =
    events.toList.map { case ShelleyUtxowEvent.UtxoEvent(u) => u }

  protected def eraOutcome(
      j: Judged,
      validation: TxEnv.Validation,
      build: ReferenceBuild
  ): Outcome =
    eraJudgment(j, validation, build) match
      case Left(failures) => Outcome.Refused(failures.toList.map(wseenOf))
      case Right((after, gov, events)) =>
        assertEquals(after.gov, j.state.gov, s"${j.name}: the stored governance state")
        // UTXO's events, embedded: the change of the deposits by the body's id, and the outputs
        // spent and made, once each
        val tells = utxoEvents(events).map(told)
        assertEquals(
          tells.collect { case Told.Deposits(id, c) => (id, c.value) },
          List((j.flat.body.id, after.deposited.value - j.state.deposited.value)),
          s"${j.name}: the deposits told"
        )
        assertEquals(tells.count(_.isInstanceOf[Told.Diff]), 1, s"${j.name}: the diff told")
        Outcome.Accepted(
          after.copy[E](gov =
            govOf.flip(ShelleyGovStateRecord.toStored[E](gov, govOf(j.state.gov), j.globals.quorum))
          )
        )

  protected def same(j: Judged, validation: TxEnv.Validation, build: ReferenceBuild): Outcome =
    val (flat, era) = (flatOutcome(j, validation, build), eraOutcome(j, validation, build))
    (flat, era) match
      case (Outcome.Accepted(f), Outcome.Accepted(e)) =>
        assertEquals(e.utxo.utxo.toMap, f.utxo.utxo.toMap, s"${j.name}: UTxO")
        assertEquals(e.utxo.utxo, f.utxo.utxo, s"${j.name}: UTxO record")
        assertEquals(e.deposited, f.deposited, s"${j.name}: deposits")
        assertEquals(e.fees, f.fees, s"${j.name}: fees")
        assertEquals(e.instantStake, f.instantStake, s"${j.name}: instant stake")
        assertEquals(e.gov, f.gov, s"${j.name}: governance state")
        assertEquals(e.donation, f.donation, s"${j.name}: donation")
      case _ => assertEquals(era, flat, s"${j.name} ($validation, $build)")
    recordedAs(
      s"${j.name} ${build.name} $validation",
      Vector(eraJudgment(j, validation, build) match
        case Left(failures) => FlatRuleCells.refused(failures.toList)
        case Right((_, _, events)) =>
          era match
            case Outcome.Accepted(state) => FlatRuleCells.admittedValue(state, events.toList)
            case refused                 => fail(s"${j.name}: $refused"))
    )
    era

  protected val builds: Vector[ReferenceBuild] = ReferenceBuild.values.toVector
  protected val policies: Vector[TxEnv.Validation] =
    Vector(TxEnv.Validation.All, TxEnv.Validation.NonStatic)

  protected def everyOutcome(j: Judged): Vector[((ReferenceBuild, TxEnv.Validation), Outcome)] =
    for
      build <- builds
      validation <- policies
    yield (build, validation) -> same(j, validation, build)

  /** UTXOW's own failures under each build and policy, by policy, every build's the same. */
  protected def ownByPolicy(j: Judged): Map[TxEnv.Validation, List[OwnKind]] =
    everyOutcome(j)
      .groupMap(_._1._2)(o => own(o._2))
      .map { (validation, os) =>
        assertEquals(os.distinct.size, 1, s"${j.name} $validation: the builds differ")
        validation -> os.head
      }

  /** The outcome under 11.1 and `All`, held to the flat rule's under every build and policy. */
  protected def everyWay(j: Judged): Outcome = everyOutcome(j).head._2

  protected def eraFailures(j: Judged): NonEmptyChain[Rec] =
    eraJudgment(j, TxEnv.Validation.All, ReferenceBuild.Release11_1) match
      case Left(failures) => failures
      case Right(_)       => fail(s"${j.name}: not refused")

  // ---- the recorded cases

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

  protected def recordedNamed(label: String): Judged =
    recorded
      .map(_.judged)
      .find(_.name.endsWith(s"/$label"))
      .getOrElse(fail(s"no recorded case $label"))

  /** A recorded case UTXO accepts and UTXOW refuses for a missing key witness alone. */
  protected def payment: Judged = recordedNamed("missing-witness")

  /** The payment with the key witnesses it lacks no longer needed: its spent outputs' addresses
    * made those of its key witnesses, so that UTXOW accepts it.
    */
  protected def signed: Judged =
    val base = payment
    val signer = base.flat.witnesses.vkeys.headOption.getOrElse(fail("no key witness"))._1
    val hash = base.ctx.verdicts.keyHash(signer)
    val known = base.known.map { (in, out) =>
      val raw = out.address.raw
      // a Shelley address's payment credential, the 28 bytes after its header, made the signer's
      val encoded = right("output")(
        Cbor.encode(
          CborValue.Arr(
            Vector(bytesOf((raw.take(1) ++ hash) ++ raw.drop(29)), uint(out.value.coin))
          ),
          Cbor.Limits.Unbounded
        )
      )
      in -> right("output")(
        FlatTxOut.fromBytes(encoded)(using xyz.kd5ujc.scarab.ledger.testByteStrings)
      )
    }
    base.copy(
      name = s"${base.name} signed",
      known = known,
      state = base.state.copy[E](utxo = UtxoTables(Utxo.fromMap(known)))
    )

  // ---- the reference's encoding of a refusal

  private def refusalItem(j: Judged): Either[LocalSubmission.NoReply, Bytes] =
    xyz.kd5ujc.scarab.node.ntc.FlatRefusal.reasonItem(
      Rejection.Ledger(
        LedgerFailure.Rejected(
          j.flat.body.id,
          eraFailures(j).map(f => flatOf(f).fold(PredicateFailure.utxo, PredicateFailure.utxow))
        )
      ),
      Some(protocolEra)
    )

  // ---- builders

  protected def arr(ns: Node*): Node = leaf(CborValue.Arr(ns.toVector))
  protected def mapOf(kvs: (Node, Node)*): Node = leaf(CborValue.Map(kvs.toVector))
  protected def bytesOf(b: Bytes): Node = leaf(CborValue.ByteString(b))

  /** The hash of a native script (`hashScript`, the tag 0 before its bytes). */
  protected def nativeHash(script: Node): Bytes =
    Blake2b.hash224.hash(
      Bytes(Vector(0.toByte)) ++ right("script")(Cbor.encode(script.value, Cbor.Limits.Unbounded))
    )

  /** A withdrawal of nothing from the testnet account of the script `script`. */
  protected def scriptWithdrawal(script: Node): Vector[(Node, Node)] => Vector[(Node, Node)] =
    put(5, mapOf(bytesOf(Bytes(Vector(0xf0.toByte)) ++ nativeHash(script)) -> uint(0)))

  /** The witnesses with the native scripts `scripts` (key 1). */
  protected def withScripts(scripts: Node*): Vector[(Node, Node)] => Vector[(Node, Node)] =
    put(1, arr(scripts*))

  protected def noKeyWitnesses: Vector[(Node, Node)] => Vector[(Node, Node)] =
    _.filterNot(f => isKey(0)(f._1))

  // ---- the tests

  recordedTest(
    "refusal-corpora-cases",
    s"$eraName: the refusal corpora's cases, the flat UTXOW's judgment and state, and the reference's bytes"
  ) {
    assertEquals(recorded.size, 8)
    val outcomes = recorded.map(r => r -> everyWay(r.judged))
    // UTXOW's own predicates refuse one, as the flat UTXOW does: a key witness missing
    val refusedByUtxow = outcomes.collect {
      case (r, Outcome.Refused(fs)) if fs.exists(_.isInstanceOf[WSeen.Own]) =>
        r.judged.name.split('/').last
    }
    assertEquals(refusedByUtxow, Vector("missing-witness"))
    assertEquals(outcomes.flatMap((_, o) => own(o)).distinct, Vector(OwnKind.MissingVKeyWitnesses))
    // those refused by UTXOW, UTXO or PPUP alone: the era rule's failures under 11.1 with every
    // check are the reference's, byte for byte
    val alone = recorded.filter(r =>
      r.families.nonEmpty && r.families.forall(Set(Family.UTXOW, Family.UTXO, Family.PPUP))
    )
    assertEquals(alone.size, 4)
    alone.foreach(r => assertEquals(refusalItem(r.judged), Right(r.reason), r.judged.name))
  }

  recordedTest(
    "payment-needed-keys",
    s"$eraName: the payment with its needed keys signing is accepted, both ways"
  ) {
    assertEquals(ownByPolicy(signed).values.toSet, Set(List.empty[OwnKind]))
    assert(everyWay(signed).isInstanceOf[Outcome.Accepted], everyWay(signed).toString)
  }

  recordedTest(
    "signatures-key-witness",
    s"$eraName: the signatures, a key witness and a bootstrap witness, on the signal alone"
  ) {
    // the body edited, so no key witness signs it
    val edited = withTx(signed)(body = put(3, uint(signed.slot + 7)))
    assertEquals(
      ownByPolicy(edited),
      Map(
        TxEnv.Validation.All -> List(OwnKind.InvalidWitnesses),
        TxEnv.Validation.NonStatic -> Nil
      )
    )
    // a bootstrap witness that signs nothing: its key is reported, and its root is a signer
    val vkey = Bytes(Vector.fill(32)(9.toByte))
    val bootstrap = arr(
      bytesOf(vkey),
      bytesOf(Bytes(Vector.fill(64)(1.toByte))),
      bytesOf(Bytes(Vector.fill(32)(2.toByte))),
      bytesOf(Bytes(Vector(0xa0.toByte)))
    )
    val booted = withTx(signed)(wits = put(2, arr(bootstrap)))
    assertEquals(
      ownByPolicy(booted),
      Map(
        TxEnv.Validation.All -> List(OwnKind.InvalidWitnesses),
        TxEnv.Validation.NonStatic -> Nil
      )
    )
    eraFailures(booted).toList.map(flatOf) match
      case List(Right(UtxowFailure.InvalidWitnesses(keys))) => assertEquals(keys, Vector(vkey))
      case other => fail(s"not the bootstrap key: $other")
    // its address root is a signer: made a genesis delegate, it meets a MIR quorum of one
    val vkeyHashes = booted.flat.witnesses.vkeys.map(w => booted.ctx.verdicts.keyHash(w._1))
    val root = (xyz.kd5ujc.scarab.ledger.TxChecks.providedKeyHashes(booted.flat, vkeyHashes) --
      vkeyHashes).headOption.getOrElse(fail("no bootstrap root"))
    val credential = arr(uint(0), bytesOf(Bytes(Vector.fill(28)(4.toByte))))
    val mir = arr(uint(6), arr(uint(0), mapOf(credential -> uint(1))))
    val rooted = withCert(withTx(booted)(body = put(4, arr(mir))))(
      ShelleyCertLens.genDelegs.modify(gs =>
        gs.headOption match
          case Some((g, pair)) => gs.updated(g, GenDelegPair(root, pair.vrf))
          case None            => fail("no genesis delegation")
      )
    )
    assertEquals(
      ownByPolicy(withQuorum(rooted, Word64.fromUnsigned(1L)))(TxEnv.Validation.NonStatic),
      Nil
    )
    assert(
      eraFailures(withQuorum(rooted, Word64.fromUnsigned(2L))).toList
        .map(flatOf)
        .contains(
          Right(UtxowFailure.MIRInsufficientGenesisSigs(Set(root)))
        )
    )
  }

  /** `validateFailedNativeScripts` and `validateMissingScripts` (`Shelley/Rules/Utxow.hs:366-388`,
    * cardano-ledger f649f975): every native script provided is run, needed or not, on the signal
    * alone, and the scripts provided are the needed ones exactly, the missing reported before the
    * extraneous.
    */
  recordedTest(
    "native-scripts-that",
    s"$eraName: native scripts that do not hold, missing and extraneous scripts"
  ) {
    // a script nothing needs that never holds
    assertEquals(
      ownByPolicy(withTx(signed)(wits = withScripts(never))),
      Map(
        TxEnv.Validation.All -> List(
          OwnKind.ScriptWitnessNotValidating,
          OwnKind.ExtraneousScriptWitnesses
        ),
        TxEnv.Validation.NonStatic -> List(OwnKind.ExtraneousScriptWitnesses)
      )
    )
    // a withdrawal from a script's account: the script missing, then provided and failing, then
    // provided and holding (the body edited: its key witnesses no longer verify)
    val missing = withTx(signed)(body = scriptWithdrawal(always))
    assertEquals(
      ownByPolicy(missing),
      Map(
        TxEnv.Validation.All -> List(OwnKind.MissingScriptWitnesses, OwnKind.InvalidWitnesses),
        TxEnv.Validation.NonStatic -> List(OwnKind.MissingScriptWitnesses)
      )
    )
    assertEquals(
      ownByPolicy(withTx(signed)(body = scriptWithdrawal(never), wits = withScripts(never))),
      Map(
        TxEnv.Validation.All -> List(OwnKind.ScriptWitnessNotValidating, OwnKind.InvalidWitnesses),
        TxEnv.Validation.NonStatic -> Nil
      )
    )
    assertEquals(
      ownByPolicy(withTx(signed)(body = scriptWithdrawal(always), wits = withScripts(always))),
      Map(
        TxEnv.Validation.All -> List(OwnKind.InvalidWitnesses),
        TxEnv.Validation.NonStatic -> Nil
      )
    )
    // the needed one missing and another provided: the missing before the extraneous
    assertEquals(
      ownByPolicy(withTx(signed)(body = scriptWithdrawal(always), wits = withScripts(never))),
      Map(
        TxEnv.Validation.All -> List(
          OwnKind.ScriptWitnessNotValidating,
          OwnKind.MissingScriptWitnesses,
          OwnKind.ExtraneousScriptWitnesses,
          OwnKind.InvalidWitnesses
        ),
        TxEnv.Validation.NonStatic -> List(
          OwnKind.MissingScriptWitnesses,
          OwnKind.ExtraneousScriptWitnesses
        )
      )
    )
    // the hashes reported are the scripts'
    eraFailures(withTx(signed)(body = scriptWithdrawal(always))).toList.map(flatOf) match
      case Right(UtxowFailure.MissingScriptWitnesses(hs)) :: _ =>
        assertEquals(hs, Set(nativeHash(always)))
      case other => fail(s"not the missing script: $other")
  }

  /** Whether the era's decoder reads a metadatum text of more than 64 bytes: Shelley's, at decoder
    * version 2, does; from version 3 the decoder refuses it (`decodeMetadatum`,
    * `Metadata.hs:153-222`, cardano-ledger f649f975).
    */
  protected def readsLongText: Boolean

  /** `validateMetadata` (`Shelley/Rules/Utxow.hs:427-443`, cardano-ledger f649f975): the body's
    * hash of the auxiliary data and the data go together, and the hash is the data's.
    * `InvalidMetadata` is reported by none of these eras: their `validateTxAuxData` holds for any
    * data (`Shelley/TxAuxData.hs:97`, `Allegra/TxAuxData.hs:104`), so a text of more than 64 bytes
    * that Shelley's decoder reads passes, and Allegra's and Mary's decoders refuse it, both ways.
    */
  recordedTest(
    "auxiliary-data-hash",
    s"$eraName: the auxiliary data: its hash missing, the data missing, a hash that differs, long"
  ) {
    val empty = Bytes(Vector(0xa0.toByte))
    val long = right("encode")(
      Cbor.encode(
        CborValue.Map(Vector(uint(1) -> leaf(CborValue.Text("x" * 65)))),
        Cbor.Limits.Unbounded
      )
    )
    val other = bytesOf(Bytes(Vector.fill(32)(1.toByte)))
    Vector(
      withTx(signed)(aux = _ => Some(empty)) -> OwnKind.MissingTxBodyMetadataHash,
      withTx(signed)(body = put(7, other), aux = _ => None) -> OwnKind.MissingTxMetadata,
      withTx(signed)(
        body = put(7, other),
        aux = _ => Some(empty)
      ) -> OwnKind.ConflictingMetadataHash
    ).foreach { (j, failure) =>
      val byPolicy = ownByPolicy(j)
      // the body is edited where the hash is, so its key witnesses no longer verify
      assert(byPolicy(TxEnv.Validation.All).contains(failure), s"$failure: $byPolicy")
      assertEquals(byPolicy(TxEnv.Validation.NonStatic), Nil, s"$failure")
    }
    // the long text with its hash
    val hashed = signed.parts.copy(auxiliaryData = Some(long))
    val body = right("body")(Cbor.decode(hashed.body)).value match
      case CborValue.Map(fields) =>
        right("encode")(
          Cbor.encode(
            CborValue.Map(put(7, bytesOf(Blake2b.hash256.hash(long)))(fields)),
            Cbor.Limits.Unbounded
          )
        )
      case other => fail(s"not a map: $other")
    val parts = hashed.copy(body = body)
    assertEquals(FlatTx.fromBlock(parts, protocolEra).isRight, readsLongText, "the flat decoder")
    assertEquals(decode(parts).isRight, readsLongText, "the era decoder")
    if readsLongText then
      assertEquals(
        ownByPolicy(
          withTx(signed)(body = put(7, bytesOf(Blake2b.hash256.hash(long))), aux = _ => Some(long))
        ),
        Map(
          TxEnv.Validation.All -> List(OwnKind.InvalidWitnesses),
          TxEnv.Validation.NonStatic -> Nil
        )
      )
  }

  /** `validateMIRInsufficientGenesisSigs` (`Shelley/Rules/Utxow.hs:449-471`, cardano-ledger
    * f649f975), after the auxiliary data, at protocol versions 2 to 4: a MIR certificate needs the
    * quorum of the genesis delegates' signatures, counted among the key witnesses' hashes (signed
    * or not), and the refusal names those that signed.
    */
  recordedTest(
    "mir-quorum-short",
    s"$eraName: the MIR quorum, short and met, at protocol versions 2 to 4"
  ) {
    val credential = arr(uint(0), bytesOf(Bytes(Vector.fill(28)(4.toByte))))
    val mir = arr(uint(6), arr(uint(0), mapOf(credential -> uint(1))))
    val withMir = withTx(signed)(body = put(4, arr(mir)))
    val signer = signed.flat.witnesses.vkeys.headOption.getOrElse(fail("no key witness"))._1
    val signerHash = signed.ctx.verdicts.keyHash(signer)
    // the signer made a genesis delegate
    val delegated = withCert(withMir)(
      ShelleyCertLens.genDelegs.modify(gs =>
        gs.headOption match
          case Some((g, pair)) => gs.updated(g, GenDelegPair(signerHash, pair.vrf))
          case None            => fail("no genesis delegation")
      )
    )
    val one = Word64.fromUnsigned(1L)
    val two = Word64.fromUnsigned(2L)
    for major <- Vector(2, 3, 4) do
      def at(j: Judged): Judged = withParams(j)(_.copy(protocolMajor = major))
      // no delegate signed: short, naming none
      val short = at(withQuorum(withMir, one))
      assertEquals(
        ownByPolicy(short),
        Map(
          TxEnv.Validation.All -> List(
            OwnKind.InvalidWitnesses,
            OwnKind.MIRInsufficientGenesisSigs
          ),
          TxEnv.Validation.NonStatic -> List(OwnKind.MIRInsufficientGenesisSigs)
        ),
        s"version $major"
      )
      assert(
        eraFailures(short).toList
          .map(flatOf)
          .contains(
            Right(UtxowFailure.MIRInsufficientGenesisSigs(Set.empty))
          )
      )
      // one delegate signed: met at a quorum of one, short at two, naming it
      assertEquals(
        ownByPolicy(at(withQuorum(delegated, one)))(TxEnv.Validation.NonStatic),
        Nil,
        s"version $major"
      )
      val twoShort = at(withQuorum(delegated, two))
      assertEquals(
        ownByPolicy(twoShort)(TxEnv.Validation.NonStatic),
        List(OwnKind.MIRInsufficientGenesisSigs),
        s"version $major"
      )
      assert(
        eraFailures(twoShort).toList
          .map(flatOf)
          .contains(
            Right(UtxowFailure.MIRInsufficientGenesisSigs(Set(signerHash)))
          )
      )
      // a quorum of zero is met by none
      assertEquals(
        ownByPolicy(at(withQuorum(withMir, Word64.zero)))(TxEnv.Validation.NonStatic),
        Nil
      )
    // the quorum narrowed to an Int (`:470`): 2^63 - 1 short, from 2^63 up a negative Int met
    assertEquals(
      ownByPolicy(withQuorum(withMir, Word64.fromUnsigned(Long.MaxValue)))(
        TxEnv.Validation.NonStatic
      ),
      List(OwnKind.MIRInsufficientGenesisSigs)
    )
    Vector(Word64.fromUnsigned(Long.MinValue), Word64.max).foreach { q =>
      assertEquals(ownByPolicy(withQuorum(withMir, q))(TxEnv.Validation.NonStatic), Nil, q.decimal)
    }
    // with no key witness, the witnesses needed come before the quorum under both policies
    val unsigned = withQuorum(withTx(signed)(body = put(4, arr(mir)), wits = noKeyWitnesses), one)
    assertEquals(
      ownByPolicy(unsigned).values.toSet,
      Set(List(OwnKind.MissingVKeyWitnesses, OwnKind.MIRInsufficientGenesisSigs))
    )
  }

  recordedTest(
    "recorded-case-under",
    s"$eraName: every recorded case under every combination of four changes, the same both ways"
  ) {
    // the key witnesses taken out, a script that never holds, auxiliary data with no hash, a MIR
    // certificate: 16 combinations of each case, each under every build and both policies
    val credential = arr(uint(0), bytesOf(Bytes(Vector.fill(28)(4.toByte))))
    val mir = arr(uint(6), arr(uint(0), mapOf(credential -> uint(1))))
    val changes: Vector[Judged => Judged] = Vector(
      j => withTx(j)(wits = noKeyWitnesses),
      j => withTx(j)(wits = withScripts(never)),
      j => withTx(j)(aux = _ => Some(Bytes(Vector(0xa0.toByte)))),
      j => withTx(j)(body = put(4, arr(mir)))
    )
    val judged = for
      r <- recorded
      mask <- 0 until (1 << changes.size)
    yield changes.zipWithIndex.foldLeft(r.judged) { case (j, (change, i)) =>
      if (mask & (1 << i)) != 0 then change(j) else j
    }
    // each case's 16 combinations judged as one row of the recording
    val outcomes = judged
      .grouped(16)
      .toVector
      .zip(recorded)
      .flatMap((js, r) => recordedGroup(r.judged.name)(js.flatMap(everyOutcome(_).map(_._2))))
    assertEquals(outcomes.size, recorded.size * 16 * builds.size * policies.size)
    assert(outcomes.exists(own(_).nonEmpty))
    assert(outcomes.exists { case Outcome.Accepted(_) => true; case _ => false })
  }

  // ---- the era-walking captures

  /** The transactions of the era in the capture in `dir`, replayed from genesis by the node's
    * rules: each block of the era that holds any, the node's state before it ticked to its slot
    * (`Tick`), and its transactions in order.
    */
  private def captured(dir: String): Vector[(SlotNo, NewEpochState[E], Vector[Block.Transaction])] =
    val setup =
      right(dir)(NodeSetup.fromDirectory(ReferenceBuild.Release11_1)(Path.of(dir, "genesis")))
    val globals = Globals(setup.globals, setup.geometry)
    val raws = Files
      .readAllLines(Path.of(dir, "blocks.hex"))
      .asScala
      .toVector
      .map(_.trim)
      .filter(_.nonEmpty)
      .map(l => right(dir)(Bytes.fromHex(l)))
    raws.zipWithIndex
      .foldLeft((setup.mirrorStart, Vector.empty[(Block.Shelley, MirrorState)])) {
        case ((state, acc), (raw, i)) =>
          val block = right(s"$dir block $i")(Block.decode(raw, setup.geometry.byron.epochSlots))
          val next = right(s"$dir block $i")(MirrorSteps.block(setup, state, block.header, raw))
          block match
            case b: Block.Shelley if b.era == protocolEra && b.transactions.nonEmpty =>
              (next, acc :+ (b, state))
            case _ => (next, acc)
      }
      ._2
      .map { (b, before) =>
        val slot = right("slot")(SlotNo.fromBigInt(b.header.slot))
        val nes = MirrorStep.nesOf(before) match
          case Some(i: EraNes.InEra[e]) =>
            NewEpochState.retype(i.era, sbe)(i.nes).getOrElse(fail(s"$dir: not $eraName"))
          case other => fail(s"$dir: $other")
        val ticked = right(s"$dir tick")(Sts(Tick.sts[E])(globals, (), nes, slot))
        (slot, ticked, b.transactions)
      }

  /** The transactions the captures hold of the era, counted so that a loader that loses one fails.
    */
  protected val capturedTransactions: Int

  /** The captures' transactions of the era, each the first of its block, judged on the node's state
    * before its block ticked to its slot: accepted under every build and policy, as the reference
    * accepted them, with the flat rule's state after. A later transaction of a block is judged on
    * the state the earlier ones left, its certificates' changes aside (DELEGS is not run here), and
    * held to the flat rule's judgment alone.
    */
  recordedTest(
    "era-walking-captures",
    s"$eraName: the era-walking captures' transactions, accepted both ways as the reference did"
  ) {
    val judged = Vector("fixtures/eras", "fixtures/chain-dep").flatMap { dir =>
      val globals = Globals(
        right(dir)(
          NodeSetup.fromDirectory(ReferenceBuild.Release11_1)(Path.of(dir, "genesis"))
        ).globals,
        right(dir)(
          NodeSetup.fromDirectory(ReferenceBuild.Release11_1)(Path.of(dir, "genesis"))
        ).geometry
      )
      captured(dir).flatMap { (slot, nes, txs) =>
        val ls = nes.es.ls
        txs.zipWithIndex
          .foldLeft((ls.utxo, Vector.empty[(Int, Outcome)])) { case ((utxo, acc), (parts, i)) =>
            val known = utxo.utxo.utxo.toMap
            val j = Judged(
              s"$dir ${slot.toBigInt} $i",
              parts,
              right("flat")(FlatTx.fromBlock(parts, protocolEra)),
              right("typed")(decode(parts)),
              known,
              govOf(utxo.gov).curPParams,
              utxo,
              certOf(ls.cert),
              globals,
              slot.toBigInt
            )
            val outcomes = everyOutcome(j)
            val next = outcomes.head._2 match
              case Outcome.Accepted(after) => after
              case Outcome.Refused(_)      => utxo
            (next, acc ++ outcomes.map(o => i -> o._2))
          }
          ._2
      }
    }
    assertEquals(judged.size, capturedTransactions * builds.size * policies.size)
    judged.foreach {
      case (0, o) => assert(o.isInstanceOf[Outcome.Accepted], o.toString)
      case _      => ()
    }
  }

  /** `ValidateNone` (`Judge.validateNone`): no predicate is checked, so no signature verdict is
    * asked for and no failure recorded (the reference's `validateTrans` skips each test,
    * `Rules/ValidationMode.hs:85-89`, cardano-ledger f649f975), and UTXO changes the state as when
    * checked.
    */
  test(
    s"$eraName: under ValidateNone no predicate is checked, no signature verified, no output read"
  ) {
    import RuleT.given
    val j = withTx(signed)(body = put(3, uint(signed.slot + 7)), wits = withScripts(never))
    val counting = CountingVerdicts(j.ctx.verdicts)
    val asked = counting.asked
    // the reads of the spent outputs UTXOW's predicates alone make (`readAt`); UTXO's change of the
    // state reads what it spends through `read`, which UTXOW never calls
    given stored: CountingStored[F, E] = CountingStored(Caps.direct)
    val gov = right("governance state")(ShelleyGovStateRecord.fromStored[E](govOf(j.state.gov)))
    val env = UtxoEnv[E](j.slot, right("parameters")(record.pparams(j.pp)), certOf.flip(j.cert))
    for build <- builds; validation <- policies do
      asked.set(0)
      stored.readsAt.set(0)
      given Judge[F, Rec] = Judge.validateNone[F, Rec]
      val result = Judgment
        .judge(
          summon[Judge[F, Rec]].nest(
            eraRule(env, j.typed, contextOf(j, validation, build), counting, j.ctx.decoder)
          ),
          RuleT.Policy.Accumulate
        )(j.globals, (j.state, gov, Chain.empty))
      result match
        case Right(Right(((after, _, _), _))) =>
          assertEquals(asked.get, 0, s"$build $validation: verdicts asked")
          assertEquals(stored.readsAt.get, 0, s"$build $validation: spent outputs read")
          // UTXO's change of the state: the inputs spent, the outputs made
          val keys = after.utxo.utxo.toMap.keySet
          val id = j.flat.body.id
          assert(j.flat.body.inputs.forall(in => !keys.contains(in)), s"$build $validation")
          assert(
            j.flat.body.outputs.indices.forall(i => keys.contains(TxIn(id, BigInt(i)))),
            s"$build $validation"
          )
        case other => fail(s"$build $validation: $other")
    // and checked, the signatures are asked for and the spent outputs read, by UTXOW and by UTXO's
    // predicates
    asked.set(0)
    stored.readsAt.set(0)
    val checked = Judgment.judge(
      summon[Judge[F, Rec]].nest(
        eraRule(
          env,
          j.typed,
          contextOf(j, TxEnv.Validation.All, ReferenceBuild.Release11_1),
          counting,
          j.ctx.decoder
        )
      ),
      RuleT.Policy.Accumulate
    )(j.globals, (j.state, gov, Chain.empty))
    assert(checked.exists(_.isLeft), checked.toString)
    assertEquals(asked.get, j.flat.witnesses.vkeys.size)
    assertEquals(stored.readsAt.get, 2)
  }

  /** The injections into the era's UTXOW failure (`InjectRuleFailure "UTXOW"`) and the embedding of
    * UTXO (`Embed (UTXO era) (UTXOW era)`), each against what the transition records.
    */
  protected def injectionsAndEmbedding(
      identity: InjectUtxowFailure[ShelleyUtxowPredFailure[E], E],
      ppup: InjectUtxowFailure[ShelleyPpupPredFailure[E], E],
      ppupExpected: ShelleyPpupPredFailure[E] => Rec,
      shelleyUtxo: ReferenceBuild => InjectUtxowFailure[ShelleyUtxoPredFailure[E], E],
      bootAttrs: ShelleyUtxoPredFailure[E],
      bootAttrsExpected: ReferenceBuild => Rec,
      embed: EmbedUtxoInUtxow[E]
  ): Unit =
    def unwrap(f: xyz.kd5ujc.scarab.ledger.era.rules.UtxowPredFailure[E]): Rec = utxowOf(f)
    def utxo(u: UtxoPredFailure[E]): Rec = ShelleyUtxowPredFailure.UtxoFailure(u)
    val hash = Bytes(Vector.fill(32)(1.toByte))
    val own = ShelleyUtxowPredFailure.MissingTxMetadata[E](hash)
    assertEquals(unwrap(identity.injectFailure(own)), own)
    val update = ShelleyPpupPredFailure.PVCannotFollowPPUP[E](
      ProtVer(
        Version.mkVersion(3).getOrElse(fail("no version")),
        xyz.kd5ujc.scarab.ledger.Unsigned
          .from[xyz.kd5ujc.scarab.ledger.Unsigned.Width.W32](BigInt(0))
          .getOrElse(fail("no minor"))
      )
    )
    // PPUP's failure, whole, in UTXO's in UTXOW's
    assertEquals(unwrap(ppup.injectFailure(update)), ppupExpected(update))
    // Shelley's UTXO failure through the standalone injection of each build, the bootstrap
    // attributes' failure, whose form differs by build in Allegra and Mary, whole
    builds.foreach(b =>
      assertEquals(unwrap(shelleyUtxo(b).injectFailure(bootAttrs)), bootAttrsExpected(b), s"$b")
    )
    val empty = ShelleyUtxoPredFailure.InputSetEmptyUTxO[E]()
    builds.foreach(b =>
      assertEquals(
        unwrap(shelleyUtxo(b).injectFailure(empty)),
        utxo(injectShelley(b).injectFailure(empty)),
        s"$b"
      )
    )
    // a recorded refusal of UTXO's alone, as UTXOW records it: UTXO's failures embedded each
    val fee = recordedNamed("fee-too-small")
    eraFailures(fee).toList.foreach {
      case ShelleyUtxowPredFailure.UtxoFailure(u) =>
        assertEquals(unwrap(embed.wrapFailed(u)), ShelleyUtxowPredFailure.UtxoFailure(u))
      case other => fail(s"not UTXO's: $other")
    }

object PreAlonzoUtxowSuite extends munit.Assertions:
  /** Stored outputs that count the reads of a set's outputs at given inputs (`readAt`). */
  final class CountingStored[F[_], E <: EraTag](underlying: StoredOutputs[F, E])
      extends StoredOutputs[F, E]:
    val readsAt = new java.util.concurrent.atomic.AtomicInteger(0)
    def read(stored: Map[TxIn, FlatTxOut]): F[UTxO[E]] = underlying.read(stored)
    override def readAt(utxo: Utxo, keys: Iterable[TxIn]): F[UTxO[E]] =
      readsAt.incrementAndGet()
      underlying.readAt(utxo, keys)

  /** Verdicts that count the signature checks asked of them. */
  final class CountingVerdicts(underlying: Verdicts) extends Verdicts:
    val asked = new java.util.concurrent.atomic.AtomicInteger(0)
    def witness(vkey: Bytes, signature: Bytes, message: Bytes) =
      asked.incrementAndGet()
      underlying.witness(vkey, signature, message)
    def opCert(
        header: xyz.kd5ujc.scarab.ledger.Header.Shelley,
        slotsPerKesPeriod: BigInt,
        maxKesEvolutions: BigInt
    ) = underlying.opCert(header, slotsPerKesPeriod, maxKesEvolutions)
    def praosVrf(
        input: xyz.kd5ujc.scarab.crypto.vrf.PraosVrfCertificate.Input,
        vkey: Bytes,
        proof: Bytes,
        output: Bytes
    ) =
      underlying.praosVrf(input, vkey, proof, output)
    def tpraosVrf(alpha: Bytes, vkey: Bytes, proof: Bytes, output: Bytes) =
      underlying.tpraosVrf(alpha, vkey, proof, output)
    def keyHash(vkey: Bytes): Bytes = underlying.keyHash(vkey)
    def takePrepared(hash: Bytes) = underlying.takePrepared(hash)

  import PreAlonzoUtxoSuite.mismatch

  /** What an event of UTXO tells, whatever its era's type. */
  enum Told:
    case Deposits(txBodyHash: Bytes, change: xyz.kd5ujc.scarab.ledger.state.Coin)
    case Diff(consumed: Set[TxIn], created: Set[TxIn])
    case Update(nextEpoch: BigInt)

  /** A failure of UTXOW: UTXOW's own as the flat failure, UTXO's as the flat failure of UTXO. */
  enum WSeen:
    case Own(failure: UtxowFailure)
    case Utxo(failure: UtxoFailure)

  /** The kind of a failure of UTXOW's own, of the constructors Shelley's UTXOW reports. */
  enum OwnKind:
    case InvalidWitnesses, MissingVKeyWitnesses, MissingScriptWitnesses, ScriptWitnessNotValidating,
      MIRInsufficientGenesisSigs, MissingTxBodyMetadataHash, MissingTxMetadata,
      ConflictingMetadataHash, InvalidMetadata, ExtraneousScriptWitnesses

  def kindOf(f: UtxowFailure): OwnKind = f match
    case UtxowFailure.InvalidWitnesses(_)           => OwnKind.InvalidWitnesses
    case UtxowFailure.MissingVKeyWitnesses(_)       => OwnKind.MissingVKeyWitnesses
    case UtxowFailure.MissingScriptWitnesses(_)     => OwnKind.MissingScriptWitnesses
    case UtxowFailure.ScriptWitnessNotValidating(_) => OwnKind.ScriptWitnessNotValidating
    case UtxowFailure.MIRInsufficientGenesisSigs(_) => OwnKind.MIRInsufficientGenesisSigs
    case UtxowFailure.MissingTxBodyMetadataHash(_)  => OwnKind.MissingTxBodyMetadataHash
    case UtxowFailure.MissingTxMetadata(_)          => OwnKind.MissingTxMetadata
    case UtxowFailure.ConflictingMetadataHash(_)    => OwnKind.ConflictingMetadataHash
    case UtxowFailure.InvalidMetadata               => OwnKind.InvalidMetadata
    case UtxowFailure.ExtraneousScriptWitnesses(_)  => OwnKind.ExtraneousScriptWitnesses
    case other => fail(s"not a failure of Shelley's UTXOW: $other")

  /** Shelley's failures of UTXOW as the flat failure, UTXO's apart. */
  def shelleyOf[E <: EraTag](f: ShelleyUtxowPredFailure[E])(using
      mirOf: MirSigners[E] =:= Set[Bytes]
  ): Either[UtxoPredFailure[E], UtxowFailure] = f match
    case ShelleyUtxowPredFailure.UtxoFailure(u) => Left(u)
    case ShelleyUtxowPredFailure.InvalidWitnessesUTXOW(ks) =>
      Right(UtxowFailure.InvalidWitnesses(ks.toList.toVector))
    case ShelleyUtxowPredFailure.MissingVKeyWitnessesUTXOW(hs) =>
      Right(UtxowFailure.MissingVKeyWitnesses(hs.toSortedSet.unsorted))
    case ShelleyUtxowPredFailure.MissingScriptWitnessesUTXOW(hs) =>
      Right(UtxowFailure.MissingScriptWitnesses(hs.toSortedSet.unsorted))
    case ShelleyUtxowPredFailure.ScriptWitnessNotValidatingUTXOW(hs) =>
      Right(UtxowFailure.ScriptWitnessNotValidating(hs.toSortedSet.unsorted))
    case ShelleyUtxowPredFailure.MIRInsufficientGenesisSigsUTXOW(signers) =>
      Right(UtxowFailure.MIRInsufficientGenesisSigs(mirOf(signers)))
    case ShelleyUtxowPredFailure.MissingTxBodyMetadataHash(h) =>
      Right(UtxowFailure.MissingTxBodyMetadataHash(h))
    case ShelleyUtxowPredFailure.MissingTxMetadata(h) => Right(UtxowFailure.MissingTxMetadata(h))
    case ShelleyUtxowPredFailure.ConflictingMetadataHash(m) =>
      Right(UtxowFailure.ConflictingMetadataHash(mismatch(m)(identity)))
    case ShelleyUtxowPredFailure.InvalidMetadata() => Right(UtxowFailure.InvalidMetadata)
    case ShelleyUtxowPredFailure.ExtraneousScriptWitnessesUTXOW(hs) =>
      Right(UtxowFailure.ExtraneousScriptWitnesses(hs.toSortedSet.unsorted))

/** Shelley's UTXOW with Shelley's UTXO ([[UtxowRule.shelleyEra]]). */
class ShelleyEraUtxowSuite
    extends PreAlonzoUtxowSuite[Shelley](RefusalEra.Shelley, ProtocolEra.Shelley, "Shelley"):
  import PreAlonzoUtxoSuite.{flatPpupOf, flatShelleyOf, right, uint}
  import PreAlonzoUtxowSuite.*

  protected def decode(parts: Block.Transaction): Either[EraTxError, Tx[TxLevel.Top, Shelley]] =
    ShelleyTx.decode(parts, StateLayout.Node11_1)
  protected def readsLongText: Boolean = true
  protected val capturedTransactions: Int = 4
  protected def injectShelley(build: ReferenceBuild): InjectShelleyUtxoFailure[Shelley] =
    ShelleyUtxo.injectShelleyFailure(build)
  protected def eraRule(
      env: UtxoEnv[Shelley],
      tx: Tx[TxLevel.Top, Shelley],
      context: UtxoContext[Shelley],
      verdicts: Verdicts,
      decoder: ScriptDecoder[Id]
  )(using Judge[F, Rec], StoredOutputs[F, Shelley]): F[Unit] =
    import RuleT.given
    import Caps.given
    summon[UtxowRule[F, Shelley]].utxowTransition(env, tx, context, verdicts, decoder)
  protected def projectUtxo(f: UtxoPredFailure[Shelley]): UtxoFailure =
    flatShelleyOf[Shelley](f)(flatPpupOf[Shelley])
  protected def told(e: UtxoEvent[Shelley]): Told = e match
    case ShelleyUtxoEvent.TotalDeposits(id, c)                          => Told.Deposits(id, c)
    case ShelleyUtxoEvent.UpdateEvent(ShelleyPpupEvent.PpupNewEpoch(n)) => Told.Update(n.toBigInt)
    case ShelleyUtxoEvent.TxUTxODiff(consumed, created) =>
      Told.Diff(consumed.unUTxO.keySet, created.unUTxO.keySet)

  /** Shelley's MultiSig (`evalMultiSig`, `Shelley/Scripts.hs:296-313`, cardano-ledger f649f975): a
    * signature of a key that signed holds, of another does not; a Timelock form is no MultiSig, so
    * Shelley's witnesses cannot carry one.
    */
  recordedTest(
    "shelley-multisig-key",
    "Shelley: a MultiSig of the key that signed holds, of another key does not"
  ) {
    val signer = signed.flat.witnesses.vkeys.headOption.getOrElse(fail("no key witness"))._1
    val ofSigner = arr(uint(0), bytesOf(signed.ctx.verdicts.keyHash(signer)))
    val ofOther = arr(uint(0), bytesOf(Bytes(Vector.fill(28)(5.toByte))))
    assertEquals(
      ownByPolicy(withTx(signed)(wits = withScripts(ofSigner))),
      Map(
        TxEnv.Validation.All -> List(OwnKind.ExtraneousScriptWitnesses),
        TxEnv.Validation.NonStatic -> List(OwnKind.ExtraneousScriptWitnesses)
      )
    )
    assertEquals(
      ownByPolicy(withTx(signed)(wits = withScripts(ofOther)))(TxEnv.Validation.All),
      List(OwnKind.ScriptWitnessNotValidating, OwnKind.ExtraneousScriptWitnesses)
    )
    // `RequireMOf 1 [the other, the signer]` holds
    val oneOf = arr(uint(3), uint(1), arr(ofOther, ofSigner))
    assertEquals(
      ownByPolicy(withTx(signed)(wits = withScripts(oneOf)))(TxEnv.Validation.All),
      List(OwnKind.ExtraneousScriptWitnesses)
    )
    // a Timelock's time start is no MultiSig: both decoders refuse the witnesses
    val timelock = arr(uint(4), uint(0))
    val parts = signed.parts
    val fields = right("decode")(Cbor.decode(parts.witnesses)).value match
      case CborValue.Map(fs) => fs
      case other             => fail(s"not a map: $other")
    val withTimelock = parts.copy(witnesses =
      right("encode")(
        Cbor.encode(CborValue.Map(withScripts(timelock)(fields)), Cbor.Limits.Unbounded)
      )
    )
    assert(decode(withTimelock).isLeft, "the era decoder read a Timelock in Shelley")
    assert(FlatTx.fromBlock(withTimelock, ProtocolEra.Shelley).isLeft, "the flat decoder did")
  }

  test("Shelley: each injection into Shelley's UTXOW failure, and UTXO's embedding") {
    // the outputs whose bootstrap attributes are too big, of the recorded case
    val outs = eraFailures(recordedNamed("utxo-bootstrap-attributes-too-big")).toList
      .collect { case ShelleyUtxowPredFailure.UtxoFailure(u) => u }
      .collectFirst { case ShelleyUtxoPredFailure.OutputBootAddrAttrsTooBig(os) => os }
      .getOrElse(fail("no bootstrap attributes' failure"))
    // the bootstrap attributes' failure: the identity in Shelley, under every build
    injectionsAndEmbedding(
      InjectUtxowFailure.shelley,
      InjectUtxowFailure.shelleyUtxo(using InjectUtxoFailure.shelleyPpup),
      p => ShelleyUtxowPredFailure.UtxoFailure(ShelleyUtxoPredFailure.UpdateFailure(p)),
      _ => InjectUtxowFailure.shelleyUtxo(using InjectUtxoFailure.shelley),
      ShelleyUtxoPredFailure.OutputBootAddrAttrsTooBig(outs),
      _ =>
        ShelleyUtxowPredFailure.UtxoFailure(ShelleyUtxoPredFailure.OutputBootAddrAttrsTooBig(outs)),
      EmbedUtxoInUtxow.shelley
    )
  }

/** The UTXOW of Allegra and Mary, Shelley's with Allegra's UTXO, and Allegra's Timelock. */
abstract class AllegraStyleUtxowSuite[E <: EraTag](
    refusalEra: RefusalEra,
    protocolEra: ProtocolEra,
    eraName: String
)(using
    ShelleyBasedEra[E],
    PreConway[E],
    ShelleyGovStateRecord[E],
    StateGovState[E] =:= StoredShelleyGovState,
    CertState[E] =:= ShelleyCertState,
    MirSigners[E] =:= Set[Bytes],
    xyz.kd5ujc.scarab.ledger.era.rules.UtxowPredFailure[E] =:= ShelleyUtxowPredFailure[E],
    StoredTxOut[E]
) extends PreAlonzoUtxowSuite[E](refusalEra, protocolEra, eraName):
  import PreAlonzoUtxoSuite.{drop, uint, put}
  import PreAlonzoUtxowSuite.*

  protected def readsLongText: Boolean = false

  /** Allegra's Timelock (`evalTimelock`, `Allegra/Scripts.hs:477-497`, cardano-ledger f649f975): a
    * time start holds when the validity interval starts at it or later, a time expiry when the
    * interval ends at it or earlier; neither holds without that bound.
    */
  recordedTest(
    "timelock-time-start",
    s"$eraName: a Timelock's time start and expiry against the validity interval"
  ) {
    val slot = signed.slot
    val start = arr(uint(4), uint(slot))
    // the validity interval: no start; a start at the lock; one before it
    assertEquals(
      ownByPolicy(withTx(signed)(wits = withScripts(start)))(TxEnv.Validation.All),
      List(OwnKind.ScriptWitnessNotValidating, OwnKind.ExtraneousScriptWitnesses)
    )
    assertEquals(
      ownByPolicy(withTx(signed)(body = put(8, uint(slot)), wits = withScripts(start)))(
        TxEnv.Validation.All
      ),
      List(OwnKind.ExtraneousScriptWitnesses, OwnKind.InvalidWitnesses)
    )
    assertEquals(
      ownByPolicy(withTx(signed)(body = put(8, uint(slot - 1)), wits = withScripts(start)))(
        TxEnv.Validation.All
      ),
      List(
        OwnKind.ScriptWitnessNotValidating,
        OwnKind.ExtraneousScriptWitnesses,
        OwnKind.InvalidWitnesses
      )
    )
    // an expiry after the interval's end holds; with no end it does not
    val expiry = arr(uint(5), uint(slot + 10))
    assertEquals(
      ownByPolicy(withTx(signed)(body = put(3, uint(slot + 10)), wits = withScripts(expiry)))(
        TxEnv.Validation.All
      ),
      List(OwnKind.ExtraneousScriptWitnesses, OwnKind.InvalidWitnesses)
    )
    assertEquals(
      ownByPolicy(withTx(signed)(body = drop(3), wits = withScripts(expiry)))(
        TxEnv.Validation.All
      ),
      List(
        OwnKind.ScriptWitnessNotValidating,
        OwnKind.ExtraneousScriptWitnesses,
        OwnKind.InvalidWitnesses
      )
    )
    // a needed Timelock: a withdrawal from its account, the script provided and holding
    assertEquals(
      ownByPolicy(
        withTx(signed)(
          body = f => put(8, uint(slot))(scriptWithdrawal(start)(f)),
          wits = withScripts(start)
        )
      ),
      Map(
        TxEnv.Validation.All -> List(OwnKind.InvalidWitnesses),
        TxEnv.Validation.NonStatic -> Nil
      )
    )
  }

/** Allegra's UTXOW, Shelley's with Allegra's UTXO ([[UtxowRule.allegraEra]]). */
class AllegraEraUtxowSuite
    extends AllegraStyleUtxowSuite[Allegra](RefusalEra.Allegra, ProtocolEra.Allegra, "Allegra"):
  import PreAlonzoUtxoSuite.{flatAllegraOf, flatPpupOf}
  import PreAlonzoUtxowSuite.*

  protected val capturedTransactions: Int = 2
  protected def decode(parts: Block.Transaction): Either[EraTxError, Tx[TxLevel.Top, Allegra]] =
    AllegraTx.decode(parts, StateLayout.Node11_1)
  protected def injectShelley(build: ReferenceBuild): InjectShelleyUtxoFailure[Allegra] =
    AllegraUtxo.injectShelleyFailure(build)
  protected def eraRule(
      env: UtxoEnv[Allegra],
      tx: Tx[TxLevel.Top, Allegra],
      context: UtxoContext[Allegra],
      verdicts: Verdicts,
      decoder: ScriptDecoder[Id]
  )(using Judge[F, Rec], StoredOutputs[F, Allegra]): F[Unit] =
    import RuleT.given
    import Caps.given
    summon[UtxowRule[F, Allegra]].utxowTransition(env, tx, context, verdicts, decoder)
  protected def projectUtxo(f: UtxoPredFailure[Allegra]): UtxoFailure =
    flatAllegraOf[Allegra](f)(flatPpupOf[Allegra])
  protected def told(e: UtxoEvent[Allegra]): Told = e match
    case AllegraUtxoEvent.TotalDeposits(id, c)                          => Told.Deposits(id, c)
    case AllegraUtxoEvent.UpdateEvent(ShelleyPpupEvent.PpupNewEpoch(n)) => Told.Update(n.toBigInt)
    case AllegraUtxoEvent.TxUTxODiff(consumed, created) =>
      Told.Diff(consumed.unUTxO.keySet, created.unUTxO.keySet)

  test("Allegra: each injection into Allegra's UTXOW failure, and UTXO's embedding") {
    // the outputs whose bootstrap attributes are too big, of the recorded case under 11.1
    val outs = eraFailures(recordedNamed("utxo-bootstrap-attributes-too-big")).toList
      .collect { case ShelleyUtxowPredFailure.UtxoFailure(u) => u }
      .collectFirst { case AllegraUtxoPredFailure.OutputTooBigUTxO(os) => os }
      .getOrElse(fail("no bootstrap attributes' failure"))
    // 11.1 makes the bootstrap attributes' failure Allegra's output too big
    // (`Allegra/Rules/Utxo.hs:374-387`, cardano-ledger f649f975); the later builds keep it
    // (`:381-394` at 9df9f98c)
    val bootAttrsExpected: ReferenceBuild => Rec = {
      case ReferenceBuild.Release11_1 =>
        ShelleyUtxowPredFailure.UtxoFailure(AllegraUtxoPredFailure.OutputTooBigUTxO(outs))
      case ReferenceBuild.Release11_2 | ReferenceBuild.Leios =>
        ShelleyUtxowPredFailure.UtxoFailure(
          AllegraUtxoPredFailure.OutputBootAddrAttrsTooBig(outs)
        )
    }
    injectionsAndEmbedding(
      InjectUtxowFailure.allegra,
      InjectUtxowFailure.allegraUtxo(using InjectUtxoFailure.allegraPpup),
      p => ShelleyUtxowPredFailure.UtxoFailure(AllegraUtxoPredFailure.UpdateFailure(p)),
      b => InjectUtxowFailure.allegraShelleyUtxo(AllegraUtxo.injectShelleyFailure(b)),
      ShelleyUtxoPredFailure.OutputBootAddrAttrsTooBig(outs),
      bootAttrsExpected,
      EmbedUtxoInUtxow.allegra
    )
    val own = AllegraUtxoPredFailure.InputSetEmptyUTxO[Allegra]()
    assertEquals(
      InjectUtxowFailure.allegraUtxo(using InjectUtxoFailure.allegra).injectFailure(own),
      ShelleyUtxowPredFailure.UtxoFailure[Allegra](own)
    )
  }

/** Mary's UTXOW, Shelley's with Allegra's UTXO at Mary ([[UtxowRule.maryEra]]). */
class MaryEraUtxowSuite
    extends AllegraStyleUtxowSuite[Mary](RefusalEra.Mary, ProtocolEra.Mary, "Mary"):
  import PreAlonzoUtxoSuite.{flatAllegraOf, flatPpupOf, put, uint}
  import PreAlonzoUtxowSuite.*

  protected val capturedTransactions: Int = 2
  protected def decode(parts: Block.Transaction): Either[EraTxError, Tx[TxLevel.Top, Mary]] =
    MaryTx.decode(parts, StateLayout.Node11_1)
  protected def injectShelley(build: ReferenceBuild): InjectShelleyUtxoFailure[Mary] =
    MaryUtxo.injectShelleyFailure(build)
  protected def eraRule(
      env: UtxoEnv[Mary],
      tx: Tx[TxLevel.Top, Mary],
      context: UtxoContext[Mary],
      verdicts: Verdicts,
      decoder: ScriptDecoder[Id]
  )(using Judge[F, Rec], StoredOutputs[F, Mary]): F[Unit] =
    import RuleT.given
    import Caps.given
    summon[UtxowRule[F, Mary]].utxowTransition(env, tx, context, verdicts, decoder)
  protected def projectUtxo(f: UtxoPredFailure[Mary]): UtxoFailure =
    flatAllegraOf[Mary](f)(flatPpupOf[Mary])
  protected def told(e: UtxoEvent[Mary]): Told = e match
    case AllegraUtxoEvent.TotalDeposits(id, c)                          => Told.Deposits(id, c)
    case AllegraUtxoEvent.UpdateEvent(ShelleyPpupEvent.PpupNewEpoch(n)) => Told.Update(n.toBigInt)
    case AllegraUtxoEvent.TxUTxODiff(consumed, created) =>
      Told.Diff(consumed.unUTxO.keySet, created.unUTxO.keySet)

  test("Mary: each injection into Mary's UTXOW failure, and UTXO's embedding") {
    // the outputs whose bootstrap attributes are too big, of the recorded case under 11.1
    val outs = eraFailures(recordedNamed("utxo-bootstrap-attributes-too-big")).toList
      .collect { case ShelleyUtxowPredFailure.UtxoFailure(u) => u }
      .collectFirst { case AllegraUtxoPredFailure.OutputTooBigUTxO(os) => os }
      .getOrElse(fail("no bootstrap attributes' failure"))
    // 11.1 makes the bootstrap attributes' failure Allegra's output too big
    // (`Allegra/Rules/Utxo.hs:374-387`, cardano-ledger f649f975); the later builds keep it
    // (`:381-394` at 9df9f98c)
    val bootAttrsExpected: ReferenceBuild => Rec = {
      case ReferenceBuild.Release11_1 =>
        ShelleyUtxowPredFailure.UtxoFailure(AllegraUtxoPredFailure.OutputTooBigUTxO(outs))
      case ReferenceBuild.Release11_2 | ReferenceBuild.Leios =>
        ShelleyUtxowPredFailure.UtxoFailure(
          AllegraUtxoPredFailure.OutputBootAddrAttrsTooBig(outs)
        )
    }
    injectionsAndEmbedding(
      InjectUtxowFailure.mary,
      InjectUtxowFailure.maryUtxo(using InjectUtxoFailure.maryPpup),
      p => ShelleyUtxowPredFailure.UtxoFailure(AllegraUtxoPredFailure.UpdateFailure(p)),
      b => InjectUtxowFailure.maryShelleyUtxo(MaryUtxo.injectShelleyFailure(b)),
      ShelleyUtxoPredFailure.OutputBootAddrAttrsTooBig(outs),
      bootAttrsExpected,
      EmbedUtxoInUtxow.mary
    )
  }

  /** Mary's minting policies are scripts needed (`getMaryScriptsNeeded`, `Mary/UTxO.hs:102-111`,
    * cardano-ledger f649f975): a mint under a policy whose script is missing, then provided.
    */
  recordedTest("mary-minting-policy", "Mary: a minting policy is a script needed") {
    val policy = always
    // one unit minted from nowhere is UTXO's (the value not conserved), not UTXOW's
    val minted =
      put(
        9,
        mapOf(bytesOf(nativeHash(policy)) -> mapOf(bytesOf(Bytes(Vector(1.toByte))) -> uint(1)))
      )
    assertEquals(
      ownByPolicy(withTx(signed)(body = minted))(TxEnv.Validation.NonStatic),
      List(OwnKind.MissingScriptWitnesses)
    )
    assertEquals(
      ownByPolicy(withTx(signed)(body = minted, wits = withScripts(policy)))(
        TxEnv.Validation.NonStatic
      ),
      Nil
    )
  }
