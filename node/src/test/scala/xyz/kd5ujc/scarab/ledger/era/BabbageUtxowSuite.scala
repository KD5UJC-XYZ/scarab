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
  Utxo,
  UtxowFailure
}
import xyz.kd5ujc.scarab.ledger.era.rules.{
  AlonzoUtxoEvent,
  AlonzoUtxowEvent,
  AlonzoUtxowPredFailure,
  BabbageUtxow,
  BabbageUtxowPredFailure,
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
import xyz.kd5ujc.scarab.ledger.state.{Babbage, UTxOState, UtxoTables, Word64}
import xyz.kd5ujc.scarab.node.mempool.{LocalSubmission, Rejection}
import xyz.kd5ujc.scarab.node.ntc.PreConwayFailureCbor
import xyz.kd5ujc.scarab.node.ntc.ReferenceRefusalSuite.Family
import xyz.kd5ujc.scarab.plutus.ScriptEvaluator
import xyz.kd5ujc.scarab.protocol.{Era as ProtocolEra, ReferenceBuild}

/** Babbage's UTXOW on the era types whole (`BabbageUtxow.utxowTransition`, cardano-ledger f649f975
  * `Babbage/Rules/Utxow.hs:283-425`): the MIR quorum (`babbageUtxowMirTransition`), then
  * `babbageUtxowTransition` 's predicates and Babbage's UTXO as its sub-rule, with Babbage's
  * failure family, its injections and the embedding of UTXO, held to the flat UTXOW (`ShelleyUtxow`
  * at Babbage, with UTXO, UTXOS and PPUP under it) and to the reference's recorded verdicts. Both
  * rules run one level below the root, where a submitted transaction's UTXOW runs (LEDGER, UTXOW),
  * under each reference build and both validation policies:
  *
  *   - the 22 Babbage V1-context submissions, the 32 Babbage cases of the refusal corpora with
  *     their states, the three of the forecast-horizon corpora and the 17 Babbage bodies of
  *     `fixtures/reference/pre-conway-utxo`: the same verdict, the same failures whole and in
  *     order, the same state after and the same scripts' counters; the reference's verdict, and its
  *     refusal byte for byte where UTXOW, UTXO, UTXOS or PPUP alone refused;
  *   - crafted cases for each predicate of UTXOW the corpora do not reach, and the MIR quorum.
  *
  * The failures of UTXO are compared as `BabbageUtxoSuite` compares them
  * ([[BabbageRecorded.Seen]]), the others as the flat failure they project to.
  */
class BabbageUtxowSuite extends FunSuite:
  import BabbageRecorded.*

  private val t = EraTx.babbage
  private val builds = ReferenceBuild.values.toVector
  private val policies = Vector(TxEnv.Validation.All, TxEnv.Validation.NonStatic)

  // ---- the era rule, one level down, in one judgment

  private type Rec = BabbageUtxowPredFailure[Babbage]
  private type Events = Chain[AlonzoUtxowEvent[Babbage]]
  private type Defect = Either[Either[ScriptVerdictUnavailable, UtxoStateDefect], LedgerDefect]
  private type S = (UTxOState[Babbage], ShelleyGovState[Babbage], Events)
  private type F[A] = RuleT[Rec, Defect, S, A]

  private object EraRun:
    import RuleT.given
    given Stateful[F, UTxOState[Babbage]] =
      summon[Stateful[F, S]].focus(Lens[S, UTxOState[Babbage]](_._1)(u => s => (u, s._2, s._3)))
    given Stateful[F, ShelleyGovState[Babbage]] =
      summon[Stateful[F, S]]
        .focus(Lens[S, ShelleyGovState[Babbage]](_._2)(g => s => (s._1, g, s._3)))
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
      given Phase2Deferral[F, Babbage] = Phase2Deferral.now
      val pp = paramsOf(j)
      val stAnnTx =
        AlonzoStAnnTx.mkAlonzoStAnnTx[Babbage](j.clock.posix, pp, eraUtxo(j), Map.empty, j.typed)
      val gov = right(s"${j.name} governance state")(
        ShelleyGovStateRecord.fromStored[Babbage](j.state.gov)
      )
      val judge = summon[Judge[F, Rec]]
      Judgment
        .judge(
          judge.nest(
            BabbageUtxow.utxowTransition[F](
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

  private type G = RuleT.Judged[PredicateFailure, LedgerFailure, Counted[UTxOState[Babbage]]]

  private def flatRun(
      j: Judged,
      validation: TxEnv.Validation,
      build: ReferenceBuild,
      evaluator: ScriptEvaluator[Id]
  ): RuleT.Outcome[PredicateFailure, LedgerFailure, Counted[UTxOState[Babbage]], Unit] =
    import RuleT.given
    val ctx = j.ctx.copy(validation = validation, referenceBuild = build, evaluator = evaluator)
    summon[Judge[G, PredicateFailure]]
      .nest(
        FlatUtxow
          .sts[Babbage]
          .transition[G](FlatUtxoEnv(ctx, j.pp, j.cert), FlatStAnnTx(j.flat, Utxo(j.known)))
      )
      .judge(RuleT.Policy.Accumulate, j.globals, Counted(j.state, PlutusStats.zero))

  // ---- what each side decided, compared as one type

  /** A failure of UTXOW: UTXOW's own as the flat failure, UTXO's as `BabbageUtxoSuite` sees it. */
  private enum WSeen:
    case Own(failure: UtxowFailure)
    case Utxo(seen: Seen)

  /** The flat purpose of a missing redeemer's in `j`, of the needed purpose whose item it is
    * ([[AlonzoPlutusPurpose.toStored]]).
    */
  private def storedPurpose(j: Judged)(
      p: AlonzoPlutusPurpose[AsItem, Babbage]
  ): xyz.kd5ujc.scarab.ledger.Purpose =
    val toAsItem = EraScript.babbage.hoistPlutusPurpose[AsIxItem, AsItem](
      [ix, it] => (a: AsIxItem[ix, it]) => AsIxItem.toAsItem(a)
    )
    needed(j, eraUtxo(j))
      .find(toAsItem(_) == p)
      .flatMap(AlonzoPlutusPurpose.toStored(_, eraUtxo(j)))
      .getOrElse(fail(s"${j.name}: $p is not a needed purpose with a flat form"))

  /** Shelley's failures of UTXOW as the flat failure, UTXO's apart. */
  private def shelleyOf(
      f: ShelleyUtxowPredFailure[Babbage]
  ): Either[UtxoPredFailure[Babbage], UtxowFailure] = f match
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
      f: AlonzoUtxowPredFailure[Babbage]
  ): Either[UtxoPredFailure[Babbage], UtxowFailure] = f match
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
    * constructor is named, each family matched on a value typed at Babbage.
    */
  private def flatUtxowOf(j: Judged)(f: Rec): Either[UtxoPredFailure[Babbage], UtxowFailure] =
    f match
      case BabbageUtxowPredFailure.AlonzoInBabbageUtxowPredFailure(a) => alonzoOf(j)(a)
      case BabbageUtxowPredFailure.UtxoFailure(u)                     => Left(u)
      case BabbageUtxowPredFailure.MalformedScriptWitnesses(hs) =>
        Right(UtxowFailure.MalformedScriptWitnesses(hs.toSortedSet.unsorted))
      case BabbageUtxowPredFailure.MalformedReferenceScripts(hs) =>
        Right(UtxowFailure.MalformedReferenceScripts(hs.toSortedSet.unsorted))
      case BabbageUtxowPredFailure.ScriptIntegrityHashMismatch(m, expected) =>
        Right(UtxowFailure.ScriptIntegrityHashMismatch(mismatch(m)(identity), expected))

  private def wseenOf(j: Judged)(f: Rec): WSeen =
    flatUtxowOf(j)(f).fold(u => WSeen.Utxo(seenOf(needed(j, eraUtxo(j)))(u)), WSeen.Own(_))

  private def flatWSeenOf(f: PredicateFailure): WSeen = f match
    case PredicateFailure.Utxow(UtxowFailure.Utxo(_)) => WSeen.Utxo(flatSeenOf(f))
    case PredicateFailure.Utxow(own)                  => WSeen.Own(own)
    case other                                        => fail(s"not a failure of UTXOW: $other")

  /** An era failure of UTXOW as the flat failure the node's refusal encoder writes. */
  private def flatWOf(j: Judged)(f: Rec): PredicateFailure =
    flatUtxowOf(j)(f).fold(flatOfWith(storedPurpose(j)), PredicateFailure.utxow)

  // ---- one judgment of UTXOW both ways

  private enum Outcome:
    case Refused(failures: List[WSeen])
    case Accepted(state: UTxOState[Babbage], counters: (Long, Long, Long))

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
  private def utxoEvents(events: Events): List[AlonzoUtxoEvent[Babbage]] =
    events.toList.map { case AlonzoUtxowEvent.WrappedShelleyEraEvent(e) =>
      e match
        case ShelleyUtxowEvent.UtxoEvent(u) => u
    }

  /** The counters the flat UTXOS keeps, as UTXOS's events give them (`BabbageUtxoSuite`). */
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
          after.copy[Babbage](gov = ShelleyGovStateRecord.toStored[Babbage](gov, j.state.gov)),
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
      Some(ProtocolEra.Babbage)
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
  private val corporaReach = Vector(
    "ExtraRedeemers",
    "ExtraneousScriptWitnesses",
    "MIRInsufficientGenesisSigs",
    "MalformedReferenceScripts",
    "MalformedScriptWitnesses",
    "MissingRedeemers",
    "MissingRequiredDatums",
    "MissingScriptWitnesses",
    "MissingVKeyWitnesses",
    "NotAllowedSupplementalDatums",
    "PPViewHashesDontMatch"
  )

  test(
    "the V1-context submissions: the flat UTXOW's judgment and state, and the reference's verdict"
  ) {
    val outcomes = v1.map((c, v) => (c, v, everyWay(v1Judged(c))))
    assertEquals(outcomes.size, 22)
    outcomes.foreach { (c, v, o) =>
      o match
        case Outcome.Accepted(_, _) => assert(v.accepted, s"${c.name}: accepted what was refused")
        case Outcome.Refused(fs) =>
          assert(!v.accepted, s"${c.name}: refused what the reference accepted")
          assert(fs.forall(_.isInstanceOf[WSeen.Utxo]), s"${c.name}: UTXOW's own refusal $fs")
    }
    assertEquals(outcomes.count(_._3.isInstanceOf[Outcome.Accepted]), 4)
  }

  test(
    "the refusal corpora's Babbage cases: the flat UTXOW's judgment and state, and the reference's bytes"
  ) {
    val outcomes = refusals.map(r => r -> everyWay(r.judged))
    assertEquals(outcomes.size, 32)
    val refusedByUtxow = outcomes.collect {
      case (r, Outcome.Refused(fs)) if fs.exists(_.isInstanceOf[WSeen.Own]) =>
        r.judged.name.split('/').last
    }
    // UTXOW's own predicates refuse 8, each as the flat UTXOW does: the MIR quorum, the witnesses,
    // the well-formed scripts, the datums and the redeemers
    assertEquals(
      refusedByUtxow,
      Vector(
        "mir-signed-intermediate-reserves",
        "mir-signed-intermediate-treasury",
        "missing-witness",
        "utxo-bad-input-missing-witness",
        "utxow-malformed-witness-and-reference-script",
        "utxow-spend-without-datum-or-redeemer",
        "utxow-spend-without-script-with-extra-datum",
        "utxow-spend-redeemer-without-datum-wrong-hash"
      )
    )
    // the corpora reach 11 of UTXOW's own failures; the crafted cases below reach the others
    assertEquals(outcomes.flatMap((_, o) => own(o)).distinct.sorted, corporaReach)
    // those refused by UTXOW, UTXO, UTXOS or PPUP alone: the era rule's failures are the
    // reference's, byte for byte
    val alone = refusals.filter(r =>
      r.families.nonEmpty &&
        r.families.forall(f => Set(Family.UTXOW, Family.UTXO, Family.UTXOS, Family.PPUP)(f))
    )
    alone.foreach(r => assertEquals(refusalItem(r.judged), Right(r.reason), r.judged.name))
    assertEquals(alone.size, 21)
    // a missing redeemer among them, its purpose in its flat form
    assert(
      alone.exists(r =>
        eraFailures(r.judged).exists(f =>
          flatUtxowOf(r.judged)(f) match
            case Right(UtxowFailure.MissingRedeemers(_)) => true
            case _                                       => false
        )
      )
    )
  }

  test(
    "the forecast-horizon corpora's Babbage cases: the flat UTXOW's judgment, the reference's bytes"
  ) {
    val outcomes = horizon.map((j, reason) => (j, reason, everyWay(j)))
    // the two ends past the horizon are UTXOS's refusals, under UTXO; UTXOW's own pass
    assertEquals(
      outcomes.map((j, reason, o) => (j.name.split('/').last, reason.isDefined, names(o))),
      Vector(
        ("plutus-upper-bound-inside-horizon-babbage", false, Nil),
        ("plutus-upper-bound-past-horizon-babbage", true, List("UTXO")),
        ("plutus-upper-bound-past-horizon-babbage", true, List("UTXO"))
      )
    )
    outcomes.foreach { (j, reason, _) =>
      reason.foreach(bytes =>
        assertEquals(
          PreConwayFailureCbor
            .applyTxError(ProtocolEra.Babbage, eraFailures(j).toList.toVector.map(flatWOf(j))),
          Right(Some(bytes)),
          j.name
        )
      )
    }
  }

  test(
    "the pre-Conway UTXO corpus's Babbage bodies: the flat UTXOW's failures, each build and policy"
  ) {
    assertEquals(measured.size, 17)
    val outcomes = measured.map(m => m.name -> everyOutcome(measuredJudged(m)))
    // no body has a witness, so each is refused for the keys of its inputs under every build and
    // policy, UTXO's failures after; UTXO's are compared with the flat rule's (`same`) and held to the
    // reference's measurements by `BabbageUtxoSuite`
    outcomes.foreach((n, os) =>
      os.foreach((k, o) => assertEquals(own(o), List("MissingVKeyWitnesses"), s"$n $k"))
    )
  }

  // ---- crafted cases, for the predicates the corpora do not reach

  private val plain = "babbage-pv8-v1-plain"

  private def arr(ns: Node*): Node = leaf(CborValue.Arr(ns.toVector))
  private def mapOf(kvs: (Node, Node)*): Node = leaf(CborValue.Map(kvs.toVector))
  private def encoded(n: Node): Bytes = right("encode")(Cbor.encode(n.value, Cbor.Limits.Unbounded))

  /** UTXOW's own failures under each build and policy, `All`'s and `NonStatic`'s apart. */
  private def ownByPolicy(j: Judged): Map[TxEnv.Validation, Set[List[String]]] =
    everyOutcome(j).groupMap(_._1._2)(o => own(o._2)).view.mapValues(_.toSet).toMap

  test("the signatures: a body its witnesses do not sign, checked on the signal alone") {
    val j = withTx(plain)(put(15, uint(0)))
    assertEquals(
      ownByPolicy(j),
      Map(
        TxEnv.Validation.All -> Set(List("InvalidWitnesses")),
        TxEnv.Validation.NonStatic -> Set(Nil)
      )
    )
  }

  /** `validateFailedBabbageScripts` (`Babbage/Rules/Utxow.hs:211-231`, cardano-ledger f649f975): a
    * needed native script that does not hold (`RequireAnyOf []`), the policy of the only mint, is
    * refused under both policies, Babbage's check being a `runTest`, where Alonzo's is on the
    * signal alone. The case's own Plutus policy is then needed no more, its script and redeemer
    * extra.
    */
  test("a needed native script that does not hold, under both policies") {
    val script = arr(uint(2), arr())
    val policy = Blake2b.hash224.hash(Bytes(Vector(0.toByte)) ++ encoded(script))
    val j = withTx(plain)(
      put(9, mapOf(bytesOf(policy) -> mapOf(bytesOf(Bytes(Vector(1.toByte))) -> uint(1)))),
      Some(put(1, arr(script)))
    )
    val byPolicy = ownByPolicy(j)
    assertEquals(
      byPolicy(TxEnv.Validation.All),
      Set(
        List(
          "ScriptWitnessNotValidating",
          "ExtraneousScriptWitnesses",
          "ExtraRedeemers",
          "InvalidWitnesses",
          "PPViewHashesDontMatch"
        )
      )
    )
    assertEquals(
      byPolicy(TxEnv.Validation.NonStatic),
      Set(
        List(
          "ScriptWitnessNotValidating",
          "ExtraneousScriptWitnesses",
          "ExtraRedeemers",
          "PPViewHashesDontMatch"
        )
      )
    )
  }

  /** `validateMetadata` (`Shelley/Rules/Utxow.hs:427-443`, cardano-ledger f649f975): at Babbage the
    * data is valid when every script in it is well formed (`validateAlonzoTxAuxData`,
    * `Alonzo/TxAuxData.hs:363-373`), so a Plutus script that does not deserialise is
    * `InvalidMetadata`.
    */
  test(
    "the auxiliary data: its hash missing, the data missing, a hash that differs, a bad script"
  ) {
    val empty = Bytes(Vector(0xa0.toByte))
    val badScript = encoded(
      leaf(CborValue.Tag(259, mapOf(uint(2) -> arr(bytesOf(Bytes(Vector(0.toByte)))))))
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
      // a body edited is signed no more; the auxiliary data is checked on the signal alone
      assert(byPolicy(TxEnv.Validation.All).forall(_.contains(failure)), s"$failure: $byPolicy")
      assert(byPolicy(TxEnv.Validation.NonStatic).forall(_.isEmpty), s"$failure: $byPolicy")
    }
  }

  test("a spent Plutus output with no datum hash, and the script integrity hash from version 11") {
    def lockedOf(j: Judged) = j.flat.body.inputs.find(in =>
      j.known
        .get(in)
        .exists(out => out.address.raw.headOption.exists(h => (h >> 4 & 1) == 1) && out.hasDatum)
    )
    val (base, locked) = refusals.iterator
      .map(_.judged)
      .flatMap(j => lockedOf(j).map(j -> _))
      .nextOption()
      .getOrElse(fail("no input a script locks with a datum"))
    val bare = output(base.known(locked).address, base.known(locked).value.coin)
    val noDatum = withKnown(base, base.known.updated(locked, bare))
    assert(own(everyWay(noDatum)).contains("UnspendableUTxONoDatumHash"))
    val wrong = withTx(plain)(put(11, bytesOf(Bytes(Vector.fill(32)(0.toByte)))))
    assert(own(everyWay(wrong)).contains("PPViewHashesDontMatch"))
    val at11 = withParams(wrong)(_.copy(protocolMajor = 11))
    assert(own(everyWay(at11)).contains("ScriptIntegrityHashMismatch"))
    // Alonzo's constructor inside Babbage's (`checkScriptIntegrityHash`,
    // `Alonzo/Rules/Utxow.hs:266-286`, cardano-ledger f649f975, through
    // `AlonzoInBabbageUtxowPredFailure`), not Babbage's own, whose tag differs; matched one family
    // at a time
    def alonzoOf(f: Rec): Option[AlonzoUtxowPredFailure[Babbage]] = f match
      case BabbageUtxowPredFailure.AlonzoInBabbageUtxowPredFailure(a) => Some(a)
      case _                                                          => None
    val integrity = eraFailures(at11).toList.flatMap(alonzoOf).collect {
      case AlonzoUtxowPredFailure.ScriptIntegrityHashMismatch(m, expected) => (m, expected)
    }
    assertEquals(integrity.size, 1)
    assert(integrity.head._2.isDefined, "the expected hash's bytes")
    assert(!eraFailures(at11).exists {
      case BabbageUtxowPredFailure.ScriptIntegrityHashMismatch(_, _) => true
      case _                                                         => false
    })
  }

  /** `babbageUtxowMirTransition` (`Babbage/Rules/Utxow.hs:283-305`, cardano-ledger f649f975): a
    * move of rewards is signed by at least the quorum of the genesis delegates; the refusal names
    * those that signed, and comes before the failures of `babbageUtxowTransition`.
    */
  test("the MIR quorum: met, and one short, the delegates that signed named first") {
    val base = refusals
      .find(_.judged.name.endsWith("/mir-signed-intermediate-reserves"))
      .getOrElse(fail("no case"))
      .judged
    def withQuorum(q: Word64): Judged =
      base.copy(globals = base.globals.copy(ledger = base.globals.ledger.copy(updateQuorum = q)))
    val signers = eraFailures(base).toList
      .map(flatUtxowOf(base))
      .collectFirst { case Right(UtxowFailure.MIRInsufficientGenesisSigs(s)) => s }
      .getOrElse(fail("no MIR failure"))
    assert(own(everyWay(base)).headOption.contains("MIRInsufficientGenesisSigs"))
    assert(
      !own(everyWay(withQuorum(Word64.fromUnsigned(signers.size.toLong))))
        .contains("MIRInsufficientGenesisSigs")
    )
    // the count is compared with the quorum narrowed to an Int (`Shelley/Rules/Utxow.hs:470`,
    // cardano-ledger f649f975; #1540): 2^63 - 1 is still short, and from 2^63 up the quorum wraps
    // to a negative Int that every count reaches
    assert(
      own(everyWay(withQuorum(Word64.fromUnsigned(Long.MaxValue)))).headOption
        .contains("MIRInsufficientGenesisSigs")
    )
    Vector(Word64.fromUnsigned(Long.MinValue), Word64.max).foreach { q =>
      assert(!own(everyWay(withQuorum(q))).contains("MIRInsufficientGenesisSigs"), q.decimal)
    }
    val short = withQuorum(Word64.fromUnsigned(signers.size.toLong + 1))
    assert(own(everyWay(short)).headOption.contains("MIRInsufficientGenesisSigs"))
    assert(
      eraFailures(short).toList
        .map(flatUtxowOf(short))
        .contains(
          Right(UtxowFailure.MIRInsufficientGenesisSigs(signers))
        )
    )
    // with an input the set does not hold, UTXO's failure comes after the quorum's, as the flat
    // rule records them
    val in = short.flat.body.inputs.head
    val known = short.known - in
    val lacking = short.copy(
      known = known,
      state = short.state.copy[Babbage](utxo = UtxoTables(Utxo.fromMap(known)))
    )
    val o = everyWay(lacking)
    assertEquals(names(o).headOption, Some("MIRInsufficientGenesisSigs"))
    assert(names(o).contains("UTXO"), names(o).toString)
  }

  /** Babbage's injections into its UTXOW failure (`Babbage/Rules/Utxow.hs:98-122`, cardano-ledger
    * f649f975) and the embedding of UTXO (`:427-439`), each on its own and against what the
    * transition records.
    */
  test("each injection into Babbage's UTXOW failure, and UTXO's embedding") {
    val hash = Bytes(Vector.fill(32)(1.toByte))
    val shelley = ShelleyUtxowPredFailure.MissingTxMetadata[Babbage](hash)
    val alonzo = AlonzoUtxowPredFailure.PPViewHashesDontMatch[Babbage](Mismatch(None, Some(hash)))
    assertEquals(
      InjectUtxowFailure.babbageShelley.injectFailure(shelley),
      BabbageUtxowPredFailure.AlonzoInBabbageUtxowPredFailure(
        AlonzoUtxowPredFailure.ShelleyInAlonzoUtxowPredFailure(shelley)
      )
    )
    assertEquals(
      InjectUtxowFailure.babbageAlonzo.injectFailure(alonzo),
      BabbageUtxowPredFailure.AlonzoInBabbageUtxowPredFailure(alonzo)
    )
    val own = BabbageUtxowPredFailure.MalformedScriptWitnesses[Babbage](
      cats.data.NonEmptySet.one(hash)(using cats.Order.fromOrdering)
    )
    assertEquals(InjectUtxowFailure.babbage.injectFailure(own), own)
    val utxo = rules.AlonzoUtxoPredFailure.NoCollateralInputs[Babbage]()
    assertEquals(
      InjectUtxowFailure
        .babbageUtxo(using rules.InjectUtxoFailure.babbageAlonzo)
        .injectFailure(utxo),
      BabbageUtxowPredFailure.UtxoFailure(rules.InjectUtxoFailure.babbageAlonzo.injectFailure(utxo))
    )
    val empty = rules.ShelleyUtxoPredFailure.InputSetEmptyUTxO[Babbage]()
    builds.foreach(b =>
      assertEquals(
        InjectUtxowFailure
          .babbageShelleyUtxo(rules.BabbageUtxo.injectShelleyFailure(b))
          .injectFailure(empty),
        BabbageUtxowPredFailure.UtxoFailure(
          rules.BabbageUtxo.injectShelleyFailure(b).injectFailure(empty)
        )
      )
    )
    // a recorded refusal of UTXO's alone, as UTXOW records it: UTXO's failures embedded each
    val fee = refusals.find(_.judged.name.endsWith("/fee-too-small")).getOrElse(fail("no case"))
    eraFailures(fee.judged).toList.foreach {
      case f @ BabbageUtxowPredFailure.UtxoFailure(u) =>
        assertEquals(EmbedUtxoInUtxow.babbage.wrapFailed(u), f)
      case other => fail(s"not UTXO's: $other")
    }
  }
