// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era

import cats.{Functor, Id, Monad}
import cats.data.{Chain, NonEmptyChain}
import cats.mtl.{Raise, Stateful, Tell}
import cats.syntax.all.*
import monocle.Lens
import munit.FunSuite
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, Node, Value as CborValue}
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.ledger.{
  LedgerDefect,
  LedgerFailure,
  PlutusStats,
  PredicateFailure,
  TxEnv,
  TxOut as FlatTxOut,
  Utxo,
  UtxowFailure
}
import xyz.kd5ujc.scarab.ledger.era.rules.{
  AlonzoUtxoEvent,
  AlonzoUtxow,
  AlonzoUtxowEvent,
  AlonzoUtxowPredFailure,
  EmbedUtxoInUtxow,
  InjectUtxowFailure,
  ShelleyUtxowEvent,
  ShelleyUtxowPredFailure,
  UtxoEnv,
  UtxoPredFailure,
  UtxoStateDefect
}
import xyz.kd5ujc.scarab.ledger.rules.{
  Counted,
  Judge,
  Judgment,
  RuleT,
  ShelleyUtxow as FlatUtxow,
  StAnnTx as FlatStAnnTx,
  UtxoEnv as FlatUtxoEnv,
  contramap,
  focus
}
import xyz.kd5ujc.scarab.ledger.state.{Alonzo, UTxOState, UtxoTables, Word64}
import xyz.kd5ujc.scarab.node.mempool.{LocalSubmission, Rejection}
import xyz.kd5ujc.scarab.node.ntc.ReferenceRefusalSuite.Family
import xyz.kd5ujc.scarab.plutus.ScriptEvaluator
import xyz.kd5ujc.scarab.protocol.{Era as ProtocolEra, ReferenceBuild}

/** Alonzo's UTXOW on the era types whole (`AlonzoUtxow.alonzoStyleWitness`, cardano-ledger f649f975
  * `Alonzo/Rules/Utxow.hs:294-414`): Alonzo's predicates, the MIR quorum among them, and Alonzo's
  * UTXO as its sub-rule, with Alonzo's failure family, its injections and the embedding of UTXO,
  * held to the flat UTXOW (`ShelleyUtxow` at Alonzo, with UTXO, UTXOS and PPUP under it) and to the
  * reference's recorded verdicts. Both rules run one level below the root, where a submitted
  * transaction's UTXOW runs (LEDGER, UTXOW), under each reference build and both validation
  * policies:
  *
  *   - the 10 Alonzo V1-context submissions, the 13 Alonzo cases of the refusal corpora with their
  *     states, the two of the forecast-horizon corpus and the 15 Alonzo bodies of
  *     `fixtures/reference/pre-conway-utxo`: the same verdict, the same failures whole and in
  *     order, the same state after and the same scripts' counters; the reference's verdict, and,
  *     under 11.1 with every check, its refusal byte for byte where UTXOW, UTXO, UTXOS or PPUP
  *     alone refused;
  *   - crafted cases for each predicate of UTXOW the corpora do not reach, the MIR quorum, and what
  *     Alonzo checks otherwise than Babbage (P1): every native script provided, on the signal
  *     alone, the missing scripts before the extraneous ones, and the MIR quorum after the
  *     witnesses.
  *
  * The failures of UTXO are compared as `AlonzoUtxoSuite` compares them ([[AlonzoRecorded.Seen]]),
  * the others as the flat failure they project to.
  */
class AlonzoUtxowSuite extends FunSuite:
  import AlonzoRecorded.*

  private val t = EraTx.alonzo
  private val builds = ReferenceBuild.values.toVector
  private val policies = Vector(TxEnv.Validation.All, TxEnv.Validation.NonStatic)

  // ---- the era rule, one level down, in one judgment

  private type Rec = AlonzoUtxowPredFailure[Alonzo]
  private type Events = Chain[AlonzoUtxowEvent[Alonzo]]
  private type Defect = Either[Either[ScriptVerdictUnavailable, UtxoStateDefect], LedgerDefect]
  private type S = (UTxOState[Alonzo], ShelleyGovState[Alonzo], Events)
  private type F[A] = RuleT[Rec, Defect, S, A]

  private object EraRun:
    import RuleT.given
    given Stateful[F, UTxOState[Alonzo]] =
      summon[Stateful[F, S]].focus(Lens[S, UTxOState[Alonzo]](_._1)(u => s => (u, s._2, s._3)))
    given Stateful[F, ShelleyGovState[Alonzo]] =
      summon[Stateful[F, S]]
        .focus(Lens[S, ShelleyGovState[Alonzo]](_._2)(g => s => (s._1, g, s._3)))
    given Tell[F, Events] = new Tell[F, Events]:
      val functor: Functor[F] = summon[Monad[F]]
      def tell(l: Events): F[Unit] = summon[Stateful[F, S]].modify((u, g, e) => (u, g, e ++ l))
    given Raise[F, ScriptVerdictUnavailable] =
      summon[Raise[F, Defect]].contramap(e => Left(Left(e)))
    given Raise[F, UtxoStateDefect] = summon[Raise[F, Defect]].contramap(e => Left(Right(e)))
    given Raise[F, LedgerDefect] = summon[Raise[F, Defect]].contramap(Right(_))

    /** UTXOW on `j` one level below the root, with the flat rule's signature verdicts and script
      * decoder.
      */
    def run(
        j: Judged,
        validation: TxEnv.Validation,
        build: ReferenceBuild,
        evaluator: ScriptEvaluator[Id]
    ): Either[Defect, Either[NonEmptyChain[Rec], S]] =
      given ScriptEvaluator[F] = request => Monad[F].unit.map(_ => evaluator.evaluate(request))
      given Phase2Deferral[F, Alonzo] = Phase2Deferral.now
      val pp = paramsOf(j)
      val stAnnTx =
        AlonzoStAnnTx.mkAlonzoStAnnTx[Alonzo](j.clock.posix, pp, eraUtxo(j), Map.empty, j.typed)
      val gov = right(s"${j.name} governance state")(
        ShelleyGovStateRecord.fromStored[Alonzo](j.state.gov)
      )
      val judge = summon[Judge[F, Rec]]
      Judgment
        .judge(
          judge.nest(
            AlonzoUtxow.alonzoStyleWitness[F, Alonzo](
              UtxoEnv(j.slot, pp, j.cert),
              stAnnTx,
              contextOf(j, validation, build),
              j.ctx.verdicts,
              j.ctx.decoder
            )
          ),
          RuleT.Policy.Accumulate
        )(j.globals, (j.state, gov, Chain.empty))
        .map(_.map(_._1))

  // ---- the flat rule, one level down

  private type G = RuleT.Judged[PredicateFailure, LedgerFailure, Counted[UTxOState[Alonzo]]]

  private def flatRun(
      j: Judged,
      validation: TxEnv.Validation,
      build: ReferenceBuild,
      evaluator: ScriptEvaluator[Id]
  ): RuleT.Outcome[PredicateFailure, LedgerFailure, Counted[UTxOState[Alonzo]], Unit] =
    import RuleT.given
    val ctx = j.ctx.copy(validation = validation, referenceBuild = build, evaluator = evaluator)
    summon[Judge[G, PredicateFailure]]
      .nest(
        FlatUtxow
          .sts[Alonzo]
          .transition[G](FlatUtxoEnv(ctx, j.pp, j.cert), FlatStAnnTx(j.flat, Utxo(j.known)))
      )
      .judge(RuleT.Policy.Accumulate, j.globals, Counted(j.state, PlutusStats.zero))

  // ---- what each side decided, compared as one type

  /** A failure of UTXOW: UTXOW's own as the flat failure, UTXO's as `AlonzoUtxoSuite` sees it. */
  private enum WSeen:
    case Own(failure: UtxowFailure)
    case Utxo(seen: Seen)

  /** The flat purpose of a missing redeemer's in `j`, of the needed purpose whose item it is
    * ([[AlonzoPlutusPurpose.toStored]]).
    */
  private def storedPurpose(j: Judged)(
      p: AlonzoPlutusPurpose[AsItem, Alonzo]
  ): xyz.kd5ujc.scarab.ledger.Purpose =
    val toAsItem = EraScript.alonzo.hoistPlutusPurpose[AsIxItem, AsItem](
      [ix, it] => (a: AsIxItem[ix, it]) => AsIxItem.toAsItem(a)
    )
    needed(j, eraUtxo(j))
      .find(toAsItem(_) == p)
      .flatMap(AlonzoPlutusPurpose.toStored(_, eraUtxo(j))(using stored))
      .getOrElse(fail(s"${j.name}: $p is not a needed purpose with a flat form"))

  /** Shelley's failures of UTXOW as the flat failure, UTXO's apart. */
  private def shelleyOf(
      f: ShelleyUtxowPredFailure[Alonzo]
  ): Either[UtxoPredFailure[Alonzo], UtxowFailure] = f match
    case ShelleyUtxowPredFailure.UtxoFailure(u) => Left(u)
    case other =>
      Right(other match
        case ShelleyUtxowPredFailure.InvalidWitnessesUTXOW(ks) =>
          UtxowFailure.InvalidWitnesses(ks.toList.toVector)
        case ShelleyUtxowPredFailure.MissingVKeyWitnessesUTXOW(hs) =>
          UtxowFailure.MissingVKeyWitnesses(hs.toSortedSet.unsorted)
        case ShelleyUtxowPredFailure.MissingScriptWitnessesUTXOW(hs) =>
          UtxowFailure.MissingScriptWitnesses(hs.toSortedSet.unsorted)
        case ShelleyUtxowPredFailure.ScriptWitnessNotValidatingUTXOW(hs) =>
          UtxowFailure.ScriptWitnessNotValidating(hs.toSortedSet.unsorted)
        case ShelleyUtxowPredFailure.MIRInsufficientGenesisSigsUTXOW(signers) =>
          UtxowFailure.MIRInsufficientGenesisSigs(signers)
        case ShelleyUtxowPredFailure.MissingTxBodyMetadataHash(h) =>
          UtxowFailure.MissingTxBodyMetadataHash(h)
        case ShelleyUtxowPredFailure.MissingTxMetadata(h) => UtxowFailure.MissingTxMetadata(h)
        case ShelleyUtxowPredFailure.ConflictingMetadataHash(m) =>
          UtxowFailure.ConflictingMetadataHash(mismatch(m)(identity))
        case ShelleyUtxowPredFailure.InvalidMetadata() => UtxowFailure.InvalidMetadata
        case ShelleyUtxowPredFailure.ExtraneousScriptWitnessesUTXOW(hs) =>
          UtxowFailure.ExtraneousScriptWitnesses(hs.toSortedSet.unsorted)
        case ShelleyUtxowPredFailure.UtxoFailure(u) => fail(s"UTXO's failure, matched above: $u"))

  private def alonzoOf(j: Judged)(
      f: AlonzoUtxowPredFailure[Alonzo]
  ): Either[UtxoPredFailure[Alonzo], UtxowFailure] = f match
    case AlonzoUtxowPredFailure.ShelleyInAlonzoUtxowPredFailure(s) => shelleyOf(s)
    case AlonzoUtxowPredFailure.MissingRedeemers(ps) =>
      Right(
        UtxowFailure.MissingRedeemers(ps.toList.toVector.map((p, h) => (storedPurpose(j)(p), h)))
      )
    case AlonzoUtxowPredFailure.MissingRequiredDatums(missing, received) =>
      Right(UtxowFailure.MissingRequiredDatums(missing.toSortedSet.unsorted, received))
    case AlonzoUtxowPredFailure.NotAllowedSupplementalDatums(unallowed, acceptable) =>
      Right(UtxowFailure.NotAllowedSupplementalDatums(unallowed.toSortedSet.unsorted, acceptable))
    case AlonzoUtxowPredFailure.PPViewHashesDontMatch(m) =>
      Right(UtxowFailure.PPViewHashesDontMatch(mismatch(m)(identity)))
    case AlonzoUtxowPredFailure.UnspendableUTxONoDatumHash(ins) =>
      Right(UtxowFailure.UnspendableUTxONoDatumHash(ins.toSortedSet.unsorted))
    case AlonzoUtxowPredFailure.ExtraRedeemers(ps) =>
      Right(UtxowFailure.ExtraRedeemers(ps.toList.toVector.map(p => (p.tag, p.ix.value))))
    case AlonzoUtxowPredFailure.ScriptIntegrityHashMismatch(m, expected) =>
      Right(UtxowFailure.ScriptIntegrityHashMismatch(mismatch(m)(identity), expected))

  /** An era failure of UTXOW as the flat failure of UTXOW's own it projects to, or UTXO's. Every
    * constructor is named, each family matched on a value typed at Alonzo.
    */
  private def flatUtxowOf(j: Judged)(f: Rec): Either[UtxoPredFailure[Alonzo], UtxowFailure] =
    alonzoOf(j)(f)

  private def wseenOf(j: Judged)(f: Rec): WSeen =
    flatUtxowOf(j)(f).fold(u => WSeen.Utxo(seenOf(needed(j, eraUtxo(j)))(u)), WSeen.Own(_))

  private def flatWSeenOf(f: PredicateFailure): WSeen = f match
    case PredicateFailure.Utxow(UtxowFailure.Utxo(_)) => WSeen.Utxo(flatSeenOf(f))
    case PredicateFailure.Utxow(own)                  => WSeen.Own(own)
    case other                                        => fail(s"not a failure of UTXOW: $other")

  /** An era failure of UTXOW as the flat failure the node's refusal encoder writes. */
  private def flatWOf(j: Judged)(f: Rec): PredicateFailure =
    flatUtxowOf(j)(f).fold(flatOfWith(Some(storedPurpose(j))), PredicateFailure.utxow)

  // ---- one judgment of UTXOW both ways

  private enum Outcome:
    case Refused(failures: List[WSeen])
    case Accepted(state: UTxOState[Alonzo], counters: (Long, Long, Long))

  private def flatOutcome(j: Judged, validation: TxEnv.Validation, build: ReferenceBuild): Outcome =
    flatRun(j, validation, build, j.ctx.evaluator) match
      case RuleT.Outcome.Refused(failures) => Outcome.Refused(failures.toList.map(flatWSeenOf))
      case RuleT.Outcome.Passed(after, _) =>
        Outcome.Accepted(
          after.state,
          (after.plutus.succeeded, after.plutus.failed, after.plutus.scripts)
        )
      case other => fail(s"${j.name}: flat defect $other")

  /** UTXO's events, out of UTXOW's, matched in two steps. */
  private def utxoEvents(events: Events): List[AlonzoUtxoEvent[Alonzo]] =
    events.toList.map { case AlonzoUtxowEvent.WrappedShelleyEraEvent(e) =>
      e match
        case ShelleyUtxowEvent.UtxoEvent(u) => u
    }

  /** The counters the flat UTXOS keeps, as UTXOS's events give them (`AlonzoUtxoSuite`). */
  private def counters(valid: Boolean, events: Events): (Long, Long, Long) =
    val utxos = utxoEvents(events).collect { case AlonzoUtxoEvent.UtxosEvent(e) => e }
    val passed = utxos.collect { case rules.AlonzoUtxosEvent.SuccessfulPlutusScriptsEvent(ps) =>
      ps.size
    }
    val failed = utxos.collect { case rules.AlonzoUtxosEvent.FailedPlutusScriptsEvent(fs) =>
      fs.size
    }
    (
      if valid && passed.nonEmpty then 1L else 0L,
      if failed.nonEmpty then 1L else 0L,
      (passed ++ failed).sum.toLong
    )

  private def eraJudgment(
      j: Judged,
      validation: TxEnv.Validation,
      build: ReferenceBuild
  ): Either[NonEmptyChain[Rec], S] =
    EraRun.run(j, validation, build, j.ctx.evaluator) match
      case Left(defect)  => fail(s"${j.name}: era defect $defect")
      case Right(judged) => judged

  private def eraOutcome(j: Judged, validation: TxEnv.Validation, build: ReferenceBuild): Outcome =
    eraJudgment(j, validation, build) match
      case Left(failures) => Outcome.Refused(failures.toList.map(wseenOf(j)))
      case Right((after, gov, events)) =>
        assertEquals(after.gov, j.state.gov, s"${j.name}: the stored governance state")
        Outcome.Accepted(
          after.copy[Alonzo](gov = ShelleyGovStateRecord.toStored[Alonzo](gov, j.state.gov)),
          counters(t.isValid(j.typed) == IsPhase2Valid.Phase2Valid, events)
        )

  /** The two outcomes under `build` and `validation`, compared whole, the state field by field. */
  private def same(j: Judged, validation: TxEnv.Validation, build: ReferenceBuild): Outcome =
    val (flat, era) = (flatOutcome(j, validation, build), eraOutcome(j, validation, build))
    (flat, era) match
      case (Outcome.Accepted(f, fc), Outcome.Accepted(e, ec)) =>
        assertEquals(e.utxo.utxo.toMap, f.utxo.utxo.toMap, s"${j.name}: UTxO")
        assertEquals(e.utxo.utxo, f.utxo.utxo, s"${j.name}: UTxO record")
        assertEquals(e.deposited, f.deposited, s"${j.name}: deposits")
        assertEquals(e.fees, f.fees, s"${j.name}: fees")
        assertEquals(e.instantStake, f.instantStake, s"${j.name}: instant stake")
        assertEquals(e.gov, f.gov, s"${j.name}: governance state")
        assertEquals(e.donation, f.donation, s"${j.name}: donation")
        assertEquals(ec, fc, s"${j.name}: counters")
      case _ => assertEquals(era, flat, s"${j.name} ($validation, $build)")
    era

  /** [[same]] under every build and both policies, each outcome by its build and policy. */
  private def everyOutcome(j: Judged): Vector[((ReferenceBuild, TxEnv.Validation), Outcome)] =
    for
      build <- builds
      validation <- policies
    yield (build, validation) -> same(j, validation, build)

  /** [[same]] under every build and both policies; the outcome under 11.1 and `All`. */
  private def everyWay(j: Judged): Outcome = everyOutcome(j).head._2

  private def eraFailures(j: Judged): NonEmptyChain[Rec] =
    eraJudgment(j, TxEnv.Validation.All, ReferenceBuild.Release11_1) match
      case Left(failures) => failures
      case Right(_)       => fail(s"${j.name}: not refused")

  private def refusalItem(j: Judged): Either[LocalSubmission.NoReply, Bytes] =
    LocalSubmission.reasonItem(
      Rejection.Ledger(LedgerFailure.Rejected(j.flat.body.id, eraFailures(j).map(flatWOf(j)))),
      Some(ProtocolEra.Alonzo)
    )

  /** The names of UTXOW's own failures, in their order, UTXO's as `UTXO`. */
  private def names(o: Outcome): List[String] = o match
    case Outcome.Refused(fs) =>
      fs.map {
        case WSeen.Own(f)  => f.productPrefix
        case WSeen.Utxo(_) => "UTXO"
      }
    case Outcome.Accepted(_, _) => Nil

  /** The names of UTXOW's own failures in `o`. */
  private def own(o: Outcome): List[String] = names(o).filterNot(_ == "UTXO")

  // ---- the recorded cases

  /** UTXOW's own failures the corpora reach, under 11.1 and `All`. */
  private val corporaReach = Vector("MissingVKeyWitnesses")

  test(
    "the V1-context submissions: the flat UTXOW's judgment and state, and the reference's verdict"
  ) {
    val outcomes = v1.map((c, v) => (c, v, everyWay(v1Judged(c))))
    assertEquals(outcomes.size, 10)
    // the reference judged them with every check (`All`): UTXOW's own predicates refuse none
    outcomes.foreach { (c, v, o) =>
      o match
        case Outcome.Accepted(_, _) => assert(v.accepted, s"${c.name}: accepted what was refused")
        case Outcome.Refused(fs) =>
          assert(!v.accepted, s"${c.name}: refused what the reference accepted")
          assert(fs.forall(_.isInstanceOf[WSeen.Utxo]), s"${c.name}: UTXOW's own refusal $fs")
    }
    assertEquals(outcomes.count(_._3.isInstanceOf[Outcome.Accepted]), 6)
  }

  test(
    "the refusal corpora's Alonzo cases: the flat UTXOW's judgment and state, and the reference's bytes"
  ) {
    val outcomes = refusals.map(r => r -> everyWay(r.judged))
    assertEquals(outcomes.size, 13)
    val refusedByUtxow = outcomes.collect {
      case (r, Outcome.Refused(fs)) if fs.exists(_.isInstanceOf[WSeen.Own]) =>
        r.judged.name.split('/').last
    }
    // UTXOW's own predicates refuse one, as the flat UTXOW does: a key witness missing
    assertEquals(refusedByUtxow, Vector("missing-witness"))
    assertEquals(outcomes.flatMap((_, o) => own(o)).distinct.sorted, corporaReach)
    // those refused by UTXOW, UTXO, UTXOS or PPUP alone: the era rule's failures are the
    // reference's, byte for byte, under 11.1 and `All`, where the corpora were recorded
    val alone = refusals.filter(r =>
      r.families.nonEmpty &&
        r.families.forall(f => Set(Family.UTXOW, Family.UTXO, Family.UTXOS, Family.PPUP)(f))
    )
    alone.foreach(r => assertEquals(refusalItem(r.judged), Right(r.reason), r.judged.name))
    assertEquals(alone.size, 9)
  }

  test("the forecast-horizon corpus's Alonzo cases: accepted as the reference accepted them") {
    val outcomes = horizon.map((j, accepted) => (j, accepted, everyWay(j)))
    assertEquals(
      outcomes.map((j, accepted, o) => (j.name.split('/').last, accepted, names(o))),
      Vector(
        ("plutus-upper-bound-inside-horizon-alonzo", true, Nil),
        ("plutus-upper-bound-past-horizon-alonzo", true, Nil)
      )
    )
  }

  test(
    "the pre-Conway UTXO corpus's Alonzo bodies: the flat UTXOW's failures, each build and policy"
  ) {
    assertEquals(measured.size, 15)
    val outcomes = measured.map(m => m.name -> everyOutcome(measuredJudged(m)))
    // no body has a witness, so each is refused for the keys of its inputs under every build and
    // policy, UTXO's failures after; UTXO's are compared with the flat rule's (`same`) and held to the
    // reference's measurements by `AlonzoUtxoSuite`
    outcomes.foreach((n, os) =>
      os.foreach((k, o) => assertEquals(own(o), List("MissingVKeyWitnesses"), s"$n $k"))
    )
  }

  // ---- crafted cases, for the predicates the corpora do not reach, and Alonzo's own order (P1)

  private val plain = "alonzo-pv6-v1-plain"

  private def arr(ns: Node*): Node = leaf(CborValue.Arr(ns.toVector))
  private def mapOf(kvs: (Node, Node)*): Node = leaf(CborValue.Map(kvs.toVector))

  /** UTXOW's own failures under each build and policy, `All`'s and `NonStatic`'s apart. */
  private def ownByPolicy(j: Judged): Map[TxEnv.Validation, Set[List[String]]] =
    everyOutcome(j).groupMap(_._1._2)(o => own(o._2)).view.mapValues(_.toSet).toMap

  /** A native script that never holds (`RequireAnyOf []`). */
  private val never = arr(uint(2), arr())

  test("the signatures: a body its witnesses do not sign, checked on the signal alone") {
    assertEquals(
      ownByPolicy(withTx(plain)(put(15, uint(0)))),
      Map(
        TxEnv.Validation.All -> Set(List("InvalidWitnesses")),
        TxEnv.Validation.NonStatic -> Set(Nil)
      )
    )
  }

  /** `validateFailedNativeScripts` and `validateMissingScripts` (`Shelley/Rules/Utxow.hs:366-388`,
    * cardano-ledger f649f975), as Alonzo runs them (`Alonzo/Rules/Utxow.hs:324-332`): every native
    * script provided is run, needed or not, on the signal alone, and the scripts provided are the
    * needed ones exactly, the missing reported before the extraneous. Babbage runs the needed
    * native scripts alone, under every policy, and reports the extraneous first (P1).
    */
  test("P1: every native script provided, on the signal alone, and the missing before the extra") {
    val extra = withTx(plain)(identity, Some(put(1, arr(never))))
    assertEquals(
      ownByPolicy(extra),
      Map(
        TxEnv.Validation.All -> Set(
          List("ScriptWitnessNotValidating", "ExtraneousScriptWitnesses")
        ),
        TxEnv.Validation.NonStatic -> Set(List("ExtraneousScriptWitnesses"))
      )
    )
    val swapped =
      withTx(plain)(
        identity,
        Some(fields => put(1, arr(never))(fields.filterNot(f => isKey(3)(f._1))))
      )
    val names = own(everyWay(swapped))
    assert(
      names.indexOf("MissingScriptWitnesses") >= 0 &&
        names.indexOf("MissingScriptWitnesses") < names.indexOf("ExtraneousScriptWitnesses"),
      names.toString
    )
    assertEquals(names.headOption, Some("ScriptWitnessNotValidating"))
    // the redeemer of the script no more provided is extra
    assert(names.contains("ExtraRedeemers"), names.toString)
  }

  /** `validateMetadata` (`Shelley/Rules/Utxow.hs:427-443`, cardano-ledger f649f975): at Alonzo the
    * data is valid when every script in it is well formed (`validateAlonzoTxAuxData`,
    * `Alonzo/TxAuxData.hs:363-373`), so a Plutus script that does not deserialise is
    * `InvalidMetadata`.
    */
  test(
    "the auxiliary data: its hash missing, the data missing, a hash that differs, a bad script"
  ) {
    val empty = Bytes(Vector(0xa0.toByte))
    val badScript = right("encode")(
      Cbor.encode(
        CborValue.Tag(259, mapOf(uint(2) -> arr(bytesOf(Bytes(Vector(0.toByte)))))),
        Cbor.Limits.Unbounded
      )
    )
    val other = bytesOf(Bytes(Vector.fill(32)(1.toByte)))
    Vector(
      withTx(plain)(identity, aux = _ => Some(empty)) -> "MissingTxBodyMetadataHash",
      withTx(plain)(put(7, other), aux = _ => None) -> "MissingTxMetadata",
      withTx(plain)(put(7, other), aux = _ => Some(empty)) -> "ConflictingMetadataHash",
      withTx(plain)(
        put(7, bytesOf(Blake2b.hash256.hash(badScript))),
        aux = _ => Some(badScript)
      ) -> "InvalidMetadata"
    ).foreach { (j, failure) =>
      val byPolicy = ownByPolicy(j)
      assert(byPolicy(TxEnv.Validation.All).forall(_.contains(failure)), s"$failure: $byPolicy")
      assert(byPolicy(TxEnv.Validation.NonStatic).forall(_.isEmpty), s"$failure: $byPolicy")
    }
  }

  /** `validateMIRInsufficientGenesisSigs` (`Shelley/Rules/Utxow.hs:449-471`, cardano-ledger
    * f649f975), which Alonzo runs after the witnesses needed (`Alonzo/Rules/Utxow.hs:354-360`) and
    * Babbage before every other predicate (`babbageUtxowMirTransition`, P1).
    */
  test("P1: the MIR quorum after the witnesses, met and short") {
    val credential = arr(uint(0), bytesOf(Bytes(Vector.fill(28)(4.toByte))))
    val mir = arr(uint(6), arr(uint(0), mapOf(credential -> uint(1))))
    val j = withTx(plain)(put(4, arr(mir)))
    def withQuorum(q: Word64): Judged =
      j.copy(globals = j.globals.copy(ledger = j.globals.ledger.copy(updateQuorum = q)))
    val one = Word64.fromUnsigned(1L)
    val short = ownByPolicy(withQuorum(one))
    assertEquals(
      short(TxEnv.Validation.All),
      Set(List("InvalidWitnesses", "MIRInsufficientGenesisSigs"))
    )
    assertEquals(short(TxEnv.Validation.NonStatic), Set(List("MIRInsufficientGenesisSigs")))
    // no genesis delegate signed: the refusal names none
    assert(
      eraFailures(withQuorum(one)).toList
        .map(flatUtxowOf(j))
        .contains(
          Right(UtxowFailure.MIRInsufficientGenesisSigs(Set.empty))
        )
    )
    assertEquals(
      ownByPolicy(withQuorum(Word64.zero))(TxEnv.Validation.NonStatic),
      Set(List.empty[String])
    )
    // the count is compared with the quorum narrowed to an Int (`Shelley/Rules/Utxow.hs:470`,
    // cardano-ledger f649f975; #1540): 2^63 - 1 is still short, and from 2^63 up the quorum wraps
    // to a negative Int that a transaction no genesis delegate signed reaches
    assertEquals(
      ownByPolicy(withQuorum(Word64.fromUnsigned(Long.MaxValue)))(TxEnv.Validation.NonStatic),
      Set(List("MIRInsufficientGenesisSigs"))
    )
    Vector(Word64.fromUnsigned(Long.MinValue), Word64.max).foreach { q =>
      assertEquals(
        ownByPolicy(withQuorum(q))(TxEnv.Validation.NonStatic),
        Set(List.empty[String]),
        q.decimal
      )
    }
    // with the key witnesses taken out, the witnesses needed (a `runTest`,
    // `Alonzo/Rules/Utxow.hs:351`, cardano-ledger f649f975) come before the quorum (a `runTest`,
    // `:358-359`) under both policies; no signature is left to verify (`runTestOnSignal`, `:348`)
    val unsigned = withTx(plain)(put(4, arr(mir)), Some(_.filterNot(f => isKey(0)(f._1))))
    val noKeys =
      unsigned.copy(globals = j.globals.copy(ledger = j.globals.ledger.copy(updateQuorum = one)))
    assertEquals(
      ownByPolicy(noKeys),
      Map(
        TxEnv.Validation.All -> Set(List("MissingVKeyWitnesses", "MIRInsufficientGenesisSigs")),
        TxEnv.Validation.NonStatic -> Set(
          List("MissingVKeyWitnesses", "MIRInsufficientGenesisSigs")
        )
      )
    )
  }

  test(
    "the datums: a spent Plutus output with none, one the witnesses lack, one extra; the integrity"
  ) {
    // the case's spent key output locked instead by its Plutus policy's script, with no datum
    val base = v1Judged(caseNamed(plain))
    val policy = base.flat.body.mint.keys.headOption.getOrElse(fail("no policy minted"))
    val spent = base.flat.body.inputs.head
    val locked = output(
      right("address")(
        xyz.kd5ujc.scarab.ledger.Address.decode(Bytes(Vector(0x70.toByte)) ++ policy)
      ),
      base.known(spent).value.coin
    )
    assert(
      own(everyWay(withKnown(base, base.known.updated(spent, locked)))).contains(
        "UnspendableUTxONoDatumHash"
      )
    )
    // the same output with a datum hash the witnesses lack
    val hash = Bytes(Vector.fill(32)(7.toByte))
    val withHash = right("output")(
      FlatTxOut.fromBytes(
        right("output")(
          Cbor.encode(
            CborValue.Arr(
              Vector(bytesOf(locked.address.raw), uint(locked.value.coin), bytesOf(hash))
            ),
            Cbor.Limits.Unbounded
          )
        )
      )(using xyz.kd5ujc.scarab.ledger.testByteStrings)
    )
    assert(
      own(everyWay(withKnown(base, base.known.updated(spent, withHash)))).contains(
        "MissingRequiredDatums"
      )
    )
    // a datum the witnesses carry that nothing needs
    val supplemental = withTx(plain)(identity, Some(put(4, arr(uint(42)))))
    assert(own(everyWay(supplemental)).contains("NotAllowedSupplementalDatums"))
    val wrong = withTx(plain)(put(11, bytesOf(Bytes(Vector.fill(32)(0.toByte)))))
    assert(own(everyWay(wrong)).contains("PPViewHashesDontMatch"))
    val at11 = withParams(wrong)(_.copy(protocolMajor = 11))
    assert(own(everyWay(at11)).contains("ScriptIntegrityHashMismatch"))
  }

  /** Alonzo's injections into its UTXOW failure (`Alonzo/Rules/Utxow.hs:120-138`, cardano-ledger
    * f649f975) and the embedding of UTXO (`:416-428`), each on its own and against what the
    * transition records.
    */
  test("each injection into Alonzo's UTXOW failure, and UTXO's embedding") {
    val hash = Bytes(Vector.fill(32)(1.toByte))
    val shelley = ShelleyUtxowPredFailure.MissingTxMetadata[Alonzo](hash)
    assertEquals(
      InjectUtxowFailure.alonzoShelley.injectFailure(shelley),
      AlonzoUtxowPredFailure.ShelleyInAlonzoUtxowPredFailure(shelley)
    )
    val alonzo = AlonzoUtxowPredFailure.PPViewHashesDontMatch[Alonzo](Mismatch(None, Some(hash)))
    assertEquals(InjectUtxowFailure.alonzo.injectFailure(alonzo), alonzo)
    def embedded(u: UtxoPredFailure[Alonzo]): Rec =
      AlonzoUtxowPredFailure.ShelleyInAlonzoUtxowPredFailure(ShelleyUtxowPredFailure.UtxoFailure(u))
    val utxo = rules.AlonzoUtxoPredFailure.NoCollateralInputs[Alonzo]()
    assertEquals(
      InjectUtxowFailure.alonzoUtxo(using rules.InjectUtxoFailure.alonzo).injectFailure(utxo),
      embedded(utxo)
    )
    val empty = rules.ShelleyUtxoPredFailure.InputSetEmptyUTxO[Alonzo]()
    builds.foreach(b =>
      assertEquals(
        InjectUtxowFailure
          .alonzoShelleyUtxo(rules.AlonzoUtxo.injectShelleyFailure(b))
          .injectFailure(empty),
        embedded(rules.AlonzoUtxo.injectShelleyFailure(b).injectFailure(empty))
      )
    )
    // a recorded refusal of UTXO's alone, as UTXOW records it: UTXO's failures embedded each
    val fee = refusals.find(_.judged.name.endsWith("/fee-too-small")).getOrElse(fail("no case"))
    eraFailures(fee.judged).toList.foreach(f =>
      flatUtxowOf(fee.judged)(f) match
        case Left(u)      => assertEquals(EmbedUtxoInUtxow.alonzo.wrapFailed(u), f)
        case Right(other) => fail(s"not UTXO's: $other")
    )
  }

  /** `hasExactSetOfRedeemers` (`Alonzo/Rules/Utxow.hs:239-262`, cardano-ledger f649f975): a needed
    * Plutus script with no redeemer, its purpose as the flat failure names it
    * ([[AlonzoPlutusPurpose.toStored]]), the minting policy at its index.
    */
  test("a needed Plutus script with no redeemer: MissingRedeemers, its purpose in its flat form") {
    val j = withTx(plain)(identity, Some(_.filterNot(f => isKey(5)(f._1))))
    val o = everyWay(j)
    assert(own(o).contains("MissingRedeemers"), own(o).toString)
    val policy = j.flat.body.mint.keys.headOption.getOrElse(fail("no policy minted"))
    val missing = eraFailures(j).toList.map(flatUtxowOf(j)).collect {
      case Right(UtxowFailure.MissingRedeemers(ps)) => ps
    }
    assertEquals(
      missing,
      List(Vector(xyz.kd5ujc.scarab.ledger.Purpose.Minting(0, policy) -> policy))
    )
  }
