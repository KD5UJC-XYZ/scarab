// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era

import cats.data.{Chain, NonEmptyChain}
import cats.syntax.all.*
import munit.FunSuite
import scala.util.chaining.*
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, Node, Value as CborValue}
import xyz.kd5ujc.scarab.ledger.{
  Certificate,
  Credential as FlatCredential,
  LedgerFailure,
  PosixClock,
  PredicateFailure,
  Ptr,
  TestLedger,
  TxEnv,
  TxIn,
  TxOut as FlatTxOut
}
import xyz.kd5ujc.scarab.ledger.era.EraDelegsRun.DelegsEra
import xyz.kd5ujc.scarab.ledger.era.PreConwayLedgerRun.{Defect, Run}
import xyz.kd5ujc.scarab.ledger.era.babbage.BabbageTestKit
import xyz.kd5ujc.scarab.ledger.era.rules.{
  AlonzoLedger,
  AlonzoUtxoEvent,
  AlonzoUtxowEvent,
  AlonzoUtxowPredFailure,
  BabbageUtxowPredFailure,
  BabbageLedgers,
  LedgerEnv,
  LedgersEnv,
  ShelleyLedgerEvent,
  ShelleyLedgerPredFailure,
  ShelleyLedgersEvent,
  ShelleyLedgersPredFailure,
  ShelleyUtxowEvent
}
import xyz.kd5ujc.scarab.ledger.rules.RuleT
import xyz.kd5ujc.scarab.ledger.state.{
  Babbage,
  Build,
  CompactCoin,
  Credential,
  EpochNo,
  LedgerState,
  ScriptHash,
  ShelleyCertState,
  Staking,
  TxIx
}
import xyz.kd5ujc.scarab.node.mempool.{LocalSubmission, Rejection}
import xyz.kd5ujc.scarab.node.ntc.PreConwayFailureCbor
import xyz.kd5ujc.scarab.plutus.ScriptEvaluator
import xyz.kd5ujc.scarab.protocol.{Era as ProtocolEra, ReferenceBuild}

/** Babbage's LEDGER and LEDGERS on the era types whole (cardano-ledger f649f975: Alonzo's
  * `ledgerTransition`, `Alonzo/Rules/Ledger.hs:90-139`, which `Babbage/Rules/Ledger.hs:108` runs,
  * and Babbage's `ledgersTransition`, `Babbage/Rules/Ledgers.hs:112-142`), with Babbage's DELEGS
  * and UTXOW under LEDGER, held to the flat LEDGER and LEDGERS (`rules.ShelleyLedger`,
  * `rules.ShelleyLedgers` at Babbage) and to the reference's recorded verdicts, under each
  * reference build and both validation policies:
  *
  *   - LEDGER at the root, where a submitted transaction is judged, every failure recorded: the 22
  *     V1-context submissions, the 32 Babbage cases of the refusal corpora with their states (each
  *     the reference's refusal byte for byte under 11.1 with every check), the three of the
  *     forecast-horizon corpora and the 17 bodies of the pre-Conway UTXO corpus, the same verdict,
  *     failures whole and in order, ledger state and scripts' counters;
  *   - LEDGERS on each of those as a sequence of one, to the first failure as the flat LEDGERS
  *     stops, with the epoch information of UTXO's context as Babbage's LEDGERS takes it, not
  *     extended: an end past the horizon has no time;
  *   - crafted cases: a transaction whose scripts fail, its certificates and withdrawals not run;
  *     UTXOW's, DELEGS's and LEDGER's withdrawals' failures together, in the reference's order; an
  *     account drained and unregistered in one transaction; and a registration in the second
  *     transaction of a sequence, at its pointer.
  *
  * UTXOW's failures are compared as `BabbageUtxowSuite` compares them ([[BabbageRecorded.WSeen]]),
  * the others as the flat failure they project to.
  */
class BabbageLedgerSuite extends FunSuite with xyz.kd5ujc.scarab.ledger.FlatRulesRecorded:
  protected def recordingName: String = "babbage-ledger.jsonl"
  import BabbageRecorded.*

  private val builds = ReferenceBuild.values.toVector
  private val policies = Vector(TxEnv.Validation.All, TxEnv.Validation.NonStatic)

  private type Rec = ShelleyLedgerPredFailure[Babbage]
  private type Ev = ShelleyLedgerEvent[Babbage]

  private val ledgerRun = Run[Babbage, Rec, Ev]
  private val ledgersRun =
    Run[Babbage, ShelleyLedgersPredFailure[Babbage], ShelleyLedgersEvent[Babbage]]

  private def govOf(j: Judged): ShelleyGovState[Babbage] =
    right(s"${j.name} governance state")(ShelleyGovStateRecord.fromStored[Babbage](j.state.gov))

  private def startOf(j: Judged): LedgerState[Babbage] = LedgerState[Babbage](j.cert, j.state)

  // ---- the era rules

  /** LEDGER on `j` at the root, its transaction annotated through the case's clock. */
  private def eraLedger(
      j: Judged,
      validation: TxEnv.Validation,
      build: ReferenceBuild
  ): Either[Defect, Either[NonEmptyChain[Rec], ledgerRun.S]] =
    val r = ledgerRun
    import RuleT.given
    import r.given
    given ScriptEvaluator[r.F] = r.evaluating(j.ctx.evaluator)
    given Phase2Deferral[r.F, Babbage] = Phase2Deferral.now
    val pp = paramsOf(j)
    val stAnnTx =
      AlonzoStAnnTx.mkAlonzoStAnnTx[Babbage](j.clock.posix, pp, eraUtxo(j), Map.empty, j.typed)
    r.judge(j.globals, (startOf(j), govOf(j), Chain.empty), RuleT.Policy.Accumulate)(
      AlonzoLedger.ledgerTransition[r.F, Babbage](
        LedgerEnv[Babbage](j.slot, None, TxIx.minBound, pp, j.account),
        stAnnTx,
        contextOf(j, validation, build),
        j.ctx.verdicts,
        j.ctx.decoder
      )
    )

  /** The environment of LEDGERS at `j`'s slot and epoch. */
  private def ledgersEnv(j: Judged): LedgersEnv[Babbage] =
    LedgersEnv[Babbage](
      j.slot,
      right("epoch")(EpochNo.fromBigInt(j.globals.epochOf(j.slot))),
      paramsOf(j),
      j.account
    )

  /** Babbage's LEDGERS on `txs` from `j`'s state under `policy`. */
  private def eraLedgers(
      j: Judged,
      txs: Vector[Tx[TxLevel.Top, Babbage]],
      validation: TxEnv.Validation,
      build: ReferenceBuild,
      policy: RuleT.Policy
  ): Either[Defect, Either[NonEmptyChain[ShelleyLedgersPredFailure[Babbage]], ledgersRun.S]] =
    val r = ledgersRun
    import RuleT.given
    import r.given
    given ScriptEvaluator[r.F] = r.evaluating(j.ctx.evaluator)
    given Phase2Deferral[r.F, Babbage] = Phase2Deferral.now
    r.judge(j.globals, (startOf(j), govOf(j), Chain.empty), policy)(
      BabbageLedgers.ledgersTransition[r.F](
        ledgersEnv(j),
        txs,
        contextOf(j, validation, build),
        j.ctx.verdicts,
        j.ctx.decoder
      )
    )

  // ---- the failures compared as one type

  /** A failure of LEDGER: UTXOW's as `BabbageUtxowSuite` sees it, DELEGS's and LEDGER's own as the
    * flat failure.
    */
  private enum LSeen:
    case Utxow(seen: WSeen)
    case Other(failure: PredicateFailure)

  /** An era failure of LEDGER as the flat failure the node's refusal encoder writes, each family
    * matched on a value typed at Babbage.
    */
  private def flatLOf(j: Judged)(f: Rec): PredicateFailure = f match
    case ShelleyLedgerPredFailure.UtxowFailure(w)  => flatWOf(j)(w)
    case ShelleyLedgerPredFailure.DelegsFailure(d) => EraDelegsRun.flatOf[Babbage](d)
    case ShelleyLedgerPredFailure.ShelleyWithdrawalsMissingAccounts(m) =>
      PredicateFailure.WithdrawalsMissingAccounts(m.map((a, c) => rewardAccount(a) -> c.value))
    case ShelleyLedgerPredFailure.ShelleyIncompleteWithdrawals(ms) =>
      PredicateFailure.IncompleteWithdrawals(
        ms.toSortedMap.toMap.map((a, m) => rewardAccount(a) -> mismatch(m)(_.value))
      )

  private def lseenOf(j: Judged)(f: Rec): LSeen = f match
    case ShelleyLedgerPredFailure.UtxowFailure(w) => LSeen.Utxow(wseenOf(j)(w))
    case other                                    => LSeen.Other(flatLOf(j)(other))

  private def flatLSeenOf(f: PredicateFailure): LSeen = f match
    case PredicateFailure.Utxow(_) => LSeen.Utxow(flatWSeenOf(f))
    case other                     => LSeen.Other(other)

  private def ledgerOf(f: ShelleyLedgersPredFailure[Babbage]): Rec = f match
    case ShelleyLedgersPredFailure.LedgerFailure(l) => l

  // ---- one judgment both ways

  private enum Outcome:
    case Refused(failures: List[LSeen])
    case Accepted(state: LedgerState[Babbage], counters: (Long, Long, Long))

  /** UTXOS's scripts and UTXO's change of the state, out of LEDGER's events, as the node's counters
    * read them ([[rules.ScriptsTold]]), each family matched on a value typed at Babbage.
    */
  private def told(events: Chain[Ev]): Chain[rules.ScriptsTold] =
    events.flatMap {
      case ShelleyLedgerEvent.UtxowEvent(w) =>
        w match
          case AlonzoUtxowEvent.WrappedShelleyEraEvent(s) =>
            s match
              case ShelleyUtxowEvent.UtxoEvent(u) =>
                u match
                  case AlonzoUtxoEvent.UtxosEvent(utxos) =>
                    utxos match
                      case rules.AlonzoUtxosEvent.SuccessfulPlutusScriptsEvent(ps) =>
                        Chain.one(rules.ScriptsTold.Passed(ps.size))
                      case rules.AlonzoUtxosEvent.FailedPlutusScriptsEvent(fs) =>
                        Chain.one(rules.ScriptsTold.Failed(fs.size))
                      case _ => Chain.empty
                  case AlonzoUtxoEvent.TotalDeposits(_, _) => Chain.one(rules.ScriptsTold.Applied)
                  case AlonzoUtxoEvent.TxUTxODiff(_, _)    => Chain.empty
      case ShelleyLedgerEvent.DelegsEvent(_) => Chain.empty
    }

  /** The counters the flat rules keep, of the transactions in order, as UTXOS's events give them: a
    * transaction's scripts are those told since the one before ended, at its failed scripts or at
    * its change of the state, as the node counts them (`ScriptsTold.counted`), so a sequence of a
    * transaction whose scripts passed and one flagged invalid whose scripts failed counts one of
    * each.
    */
  private def counters(events: Chain[Ev]): (Long, Long, Long) =
    val stats = rules.ScriptsTold.counted(told(events), 0L)
    (stats.succeeded, stats.failed, stats.scripts)

  private def accepted(j: Judged, after: ledgerRun.S): Outcome =
    val (ls, gov, events) = after
    assertEquals(ls.utxo.gov, j.state.gov, s"${j.name}: the stored governance state")
    Outcome.Accepted(
      ls.copy[Babbage](utxo =
        ls.utxo.copy[Babbage](gov =
          ShelleyGovStateRecord.toStored[Babbage](
            gov,
            j.state.gov,
            xyz.kd5ujc.scarab.ledger.state.Word64.fromUnsigned(5L)
          )
        )
      ),
      counters(events)
    )

  private def eraOutcome(j: Judged, validation: TxEnv.Validation, build: ReferenceBuild): Outcome =
    eraLedger(j, validation, build) match
      case Left(defect)          => fail(s"${j.name}: era defect $defect")
      case Right(Left(failures)) => Outcome.Refused(failures.toList.map(lseenOf(j)))
      case Right(Right(after)) =>
        accepted(j, after)

  private def flatCtx(j: Judged, validation: TxEnv.Validation, build: ReferenceBuild): TxEnv =
    j.ctx.copy(validation = validation, referenceBuild = build)

  private def flatOutcome(j: Judged, validation: TxEnv.Validation, build: ReferenceBuild): Outcome =
    PreConwayLedgerRun.flatLedger[Babbage](
      j.globals,
      flatCtx(j, validation, build),
      j.account,
      startOf(j),
      j.flat
    ) match
      case RuleT.Outcome.Refused(failures) => Outcome.Refused(failures.toList.map(flatLSeenOf))
      case RuleT.Outcome.Passed(after, _) =>
        Outcome.Accepted(
          after.state,
          (after.plutus.succeeded, after.plutus.failed, after.plutus.scripts)
        )
      case other => fail(s"${j.name}: flat defect $other")

  /** Two accepted outcomes, compared field by field, then whole. */
  private def sameState(what: String, e: Outcome, f: Outcome): Unit = (e, f) match
    case (Outcome.Accepted(es, ec), Outcome.Accepted(fs, fc)) =>
      assertEquals(es.utxo.utxo.utxo.toMap, fs.utxo.utxo.utxo.toMap, s"$what: UTxO")
      assertEquals(es.utxo.deposited, fs.utxo.deposited, s"$what: deposits")
      assertEquals(es.utxo.fees, fs.utxo.fees, s"$what: fees")
      assertEquals(es.utxo.instantStake, fs.utxo.instantStake, s"$what: instant stake")
      assertEquals(es.utxo.gov, fs.utxo.gov, s"$what: governance state")
      assertEquals(es.cert, fs.cert, s"$what: certificate state")
      assertEquals(es, fs, s"$what: ledger state")
      assertEquals(ec, fc, s"$what: counters")
    case _ => assertEquals(e, f, what)

  /** The era LEDGER's judgment of `j` under `build` and `validation` as the recording holds it: the
    * failures whole and their encoding, or the state after, the events and the counters.
    */
  private def eraCell(j: Judged, validation: TxEnv.Validation, build: ReferenceBuild): String =
    eraLedger(j, validation, build) match
      case Right(Left(failures)) =>
        FlatRuleCells.refused(failures.toList) + ":" +
          xyz.kd5ujc.scarab.node.ntc.LedgerFailureCbor
            .applyTxError(xyz.kd5ujc.scarab.ledger.era.rules.LedgerMempoolEra.SBabbage, failures)
            .fold(FlatRuleCells.value, b => FlatRuleCells.bytes(Some(b)))
          // and each missing redeemer's purpose as the reference's encoder writes it: its index,
          // and a spending purpose's input with the output it resolves to
          + ":" + xyz.kd5ujc.scarab.ledger.FlatRecording
            .cell(failures.toList.flatMap(missingRedeemers(j)))
      case Right(Right(after)) =>
        accepted(j, after) match
          case Outcome.Accepted(ls, counted) => FlatRuleCells.admitted(ls, after._3.toList, counted)
          case other                         => fail(s"${j.name}: $other")
      case Left(defect) => fail(s"${j.name}: era defect $defect")

  /** The purposes of a `MissingRedeemers` failure in UTXOW in their stored form
    * ([[AlonzoPlutusPurpose.toStored]]), each with its script hash; none of another failure.
    */
  private def missingRedeemers(j: Judged)(f: Rec): List[Any] =
    f match
      case ShelleyLedgerPredFailure.UtxowFailure(w) => utxowMissing(j)(w)
      case _                                        => Nil

  // matched a family at a time, each typed at Babbage
  private def utxowMissing(j: Judged)(w: BabbageUtxowPredFailure[Babbage]): List[Any] = w match
    case BabbageUtxowPredFailure.AlonzoInBabbageUtxowPredFailure(a) => alonzoMissing(j)(a)
    case _                                                          => Nil

  private def alonzoMissing(j: Judged)(a: AlonzoUtxowPredFailure[Babbage]): List[Any] = a match
    case AlonzoUtxowPredFailure.MissingRedeemers(ps) =>
      ps.toList.map((p, h) => (BabbageRecorded.storedPurpose(j)(p), h))
    case _ => Nil

  /** LEDGER both ways under `build` and `validation`, compared whole. */
  private def same(j: Judged, validation: TxEnv.Validation, build: ReferenceBuild): Outcome =
    val era = eraOutcome(j, validation, build)
    sameState(s"${j.name} ($validation, $build)", era, flatOutcome(j, validation, build))
    sameBytes(j, validation, build)
    sameRun(j, validation, build)
    recordedAs(s"${j.name} ${build.name} $validation", Vector(eraCell(j, validation, build)))
    era

  /** The pool's run of the era (`LedgerMempoolRun`, #85) on `j`: `applyTxWithValidation` from the
    * case's state at `mkMempoolEnv` of its slot, its annotation through the run's own clock and its
    * governance state written back into the node's record, under `build` and `validation`: the era
    * LEDGER's failures, or the flat rules' ledger state.
    */
  private def sameRun(j: Judged, validation: TxEnv.Validation, build: ReferenceBuild): Unit =
    val run = xyz.kd5ujc.scarab.ledger.era.rules.LedgerMempoolEra.SBabbage.run
    val context = contextOf(j, validation, build)
    val globals = j.globals.copy(ledger = j.globals.ledger.copy(referenceBuild = build))
    val judging = xyz.kd5ujc.scarab.ledger.era.rules.LedgerMempoolRun.Judging(
      globals,
      context.netId,
      context.systemStart,
      context.epochInfo,
      j.ctx.evaluator,
      j.ctx.verdicts,
      j.ctx.decoder
    )
    val what = s"${j.name} ($validation, $build): the pool's run"
    val outcome = run.applyTxWithValidation(
      judging,
      run.mkMempoolEnv(j.slot, paramsOf(j), j.account),
      startOf(j),
      j.typed,
      validation
    )
    (outcome, eraLedger(j, validation, build), flatOutcome(j, validation, build)) match
      // the failures as printed and as written: a script's failure holds the context it ran with,
      // which compares by identity
      case (Right(Left(refused)), Right(Left(failures)), _) =>
        assertEquals(refused.failures.toString, failures.toString, what)
        val era = xyz.kd5ujc.scarab.ledger.era.rules.LedgerMempoolEra.SBabbage
        assertEquals(
          xyz.kd5ujc.scarab.node.ntc.LedgerFailureCbor
            .applyTxError(era, refused.failures)
            .map(_.hex),
          xyz.kd5ujc.scarab.node.ntc.LedgerFailureCbor.applyTxError(era, failures).map(_.hex),
          what
        )
      case (Right(Right((after, _))), _, Outcome.Accepted(state, _)) =>
        assertEquals(after, state, what)
      case other => fail(s"$what: $other")

  /** Where both refuse, the era encoder's refusal (`LedgerFailureCbor`) is the flat encoder's
    * (`PreConwayFailureCbor`), byte for byte, the flat one where it has an encoding (#85, the
    * pool's switch to the era rules).
    */
  private def sameBytes(j: Judged, validation: TxEnv.Validation, build: ReferenceBuild): Unit =
    (
      eraLedger(j, validation, build),
      PreConwayLedgerRun.flatLedger[Babbage](
        j.globals,
        flatCtx(j, validation, build),
        j.account,
        startOf(j),
        j.flat
      )
    ) match
      case (Right(Left(eraFailures)), RuleT.Outcome.Refused(flatFailures)) =>
        PreConwayFailureCbor.applyTxError(ProtocolEra.Babbage, flatFailures.toList.toVector) match
          case Right(Some(flat)) =>
            assertEquals(
              xyz.kd5ujc.scarab.node.ntc.LedgerFailureCbor
                .applyTxError(
                  xyz.kd5ujc.scarab.ledger.era.rules.LedgerMempoolEra.SBabbage,
                  eraFailures
                )
                .map(_.hex),
              Right(flat.hex),
              s"${j.name} ($validation, $build): the era's bytes"
            )
          case _ => ()
      case _ => ()

  private def everyOutcome(j: Judged): Vector[((ReferenceBuild, TxEnv.Validation), Outcome)] =
    for
      build <- builds
      validation <- policies
    yield (build, validation) -> same(j, validation, build)

  /** LEDGER both ways under every build and both policies; the outcome under 11.1 and `All`. */
  private def everyWay(j: Judged): Outcome = everyOutcome(j).head._2

  private def eraFailures(j: Judged): NonEmptyChain[Rec] =
    eraLedger(j, TxEnv.Validation.All, ReferenceBuild.Release11_1) match
      case Right(Left(failures)) => failures
      case other                 => fail(s"${j.name}: not refused: $other")

  private def refusalItem(j: Judged): Either[LocalSubmission.NoReply, Bytes] =
    LocalSubmission.reasonItem(
      Rejection.EarlierRefused(
        j.flat.body.id,
        xyz.kd5ujc.scarab.node.mempool.EarlierRefusal(
          xyz.kd5ujc.scarab.ledger.era.rules.LedgerMempoolEra.SBabbage,
          eraFailures(j)
        )
      ),
      Some(ProtocolEra.Babbage)
    )

  /** The names of the failures in their order: UTXO's as `UTXO`, the others their rule's. */
  private def names(o: Outcome): List[String] = o match
    case Outcome.Refused(fs) =>
      fs.map {
        case LSeen.Utxow(WSeen.Own(f))  => f.productPrefix
        case LSeen.Utxow(WSeen.Utxo(_)) => "UTXO"
        case LSeen.Other(f)             => f.ruleName
      }
    case Outcome.Accepted(_, _) => Nil

  // ---- LEDGERS both ways, to the first failure

  /** The clock Babbage's LEDGERS annotates through: UTXO's context's epoch information as it is. */
  private def ledgersClock(j: Judged): PosixClock =
    PosixClock.Forecast(systemStartOf(j.clock), j.epochInfo)

  private def flatSeq(
      j: Judged,
      txs: Vector[xyz.kd5ujc.scarab.ledger.Tx],
      validation: TxEnv.Validation,
      build: ReferenceBuild
  ): Outcome =
    PreConwayLedgerRun.flatLedgers[Babbage](
      j.globals,
      flatCtx(j, validation, build).copy(clock = Some(ledgersClock(j))),
      j.account,
      startOf(j),
      txs
    ) match
      case Left(LedgerFailure.Rejected(_, failures)) =>
        Outcome.Refused(failures.toList.map(flatLSeenOf))
      case Left(other) => fail(s"${j.name}: flat defect $other")
      case Right(after) =>
        Outcome.Accepted(
          after.state,
          (after.plutus.succeeded, after.plutus.failed, after.plutus.scripts)
        )

  /** The case of the transaction of `txs` the era's LEDGERS refuses, with the UTxO set it was
    * judged on, the state the transactions before it left: the first whose prefix is refused.
    */
  private def failingIn(
      j: Judged,
      txs: Vector[(xyz.kd5ujc.scarab.ledger.Tx, Tx[TxLevel.Top, Babbage])],
      validation: TxEnv.Validation,
      build: ReferenceBuild,
      policy: RuleT.Policy
  ): Judged =
    val refused = (1 to txs.size)
      .find(n =>
        eraLedgers(j, txs.take(n).map(_._2), validation, build, policy) match
          case Right(Left(_)) => true
          case _              => false
      )
      .getOrElse(fail(s"${j.name}: no prefix refused"))
    val before =
      if refused == 1 then j.state
      else
        eraLedgers(j, txs.take(refused - 1).map(_._2), validation, build, policy) match
          case Right(Right((ls, _, _))) => ls.utxo
          case other                    => fail(s"${j.name}: the prefix before refused: $other")
    val (flat, typed) = txs(refused - 1)
    j.copy(flat = flat, typed = typed, known = before.utxo.utxo.toMap)

  private def eraSeq(
      j: Judged,
      txs: Vector[(xyz.kd5ujc.scarab.ledger.Tx, Tx[TxLevel.Top, Babbage])],
      validation: TxEnv.Validation,
      build: ReferenceBuild,
      policy: RuleT.Policy
  ): Outcome =
    eraLedgers(j, txs.map(_._2), validation, build, policy) match
      case Left(defect) => fail(s"${j.name}: era defect $defect")
      case Right(Left(failures)) =>
        val at = failingIn(j, txs, validation, build, policy)
        Outcome.Refused(failures.toList.map(ledgerOf).map(lseenOf(at)))
      case Right(Right((ls, gov, events))) =>
        accepted(
          j,
          (
            ls,
            gov,
            events.flatMap { case ShelleyLedgersEvent.LedgerEvent(e) => Chain.one(e) }
          )
        )

  /** LEDGERS both ways on `txs` (of `j` 's state), to the first failure, under every build and both
    * policies; the outcome under 11.1 and `All`.
    */
  private def sameSeq(
      j: Judged,
      txs: Vector[(xyz.kd5ujc.scarab.ledger.Tx, Tx[TxLevel.Top, Babbage])]
  ): Outcome =
    val outcomes = for
      build <- builds
      validation <- policies
    yield
      val era = eraSeq(j, txs, validation, build, RuleT.Policy.FirstFailure)
      sameState(
        s"${j.name} LEDGERS ($validation, $build)",
        era,
        flatSeq(j, txs.map(_._1), validation, build)
      )
      recordedAs(
        s"${j.name} LEDGERS of ${txs.size} ${build.name} $validation",
        Vector(
          eraLedgers(j, txs.map(_._2), validation, build, RuleT.Policy.FirstFailure) match
            case Right(Left(failures)) => FlatRuleCells.refused(failures.toList)
            case Right(Right((ls, gov, events))) =>
              val ledgerEvents =
                events.flatMap { case ShelleyLedgersEvent.LedgerEvent(e) => Chain.one(e) }
              accepted(j, (ls, gov, ledgerEvents)) match
                case Outcome.Accepted(after, counted) =>
                  FlatRuleCells.admitted(after, events.toList, counted)
                case other => fail(s"${j.name}: $other")
            case Left(defect) => fail(s"${j.name}: era defect $defect")
        )
      )
      era
    outcomes.head

  private def single(j: Judged): Outcome = sameSeq(j, Vector(j.flat -> j.typed))

  // ---- the recorded cases

  recordedTest(
    "v1-context-submissions",
    "the V1-context submissions: the flat LEDGER and LEDGERS, and the reference's verdict"
  ) {
    val outcomes = v1.map((c, v) => (c, v, everyWay(v1Judged(c)), single(v1Judged(c))))
    assertEquals(outcomes.size, 22)
    outcomes.foreach { (c, v, o, seq) =>
      assertEquals(o.isInstanceOf[Outcome.Accepted], v.accepted, c.name)
      assertEquals(seq.isInstanceOf[Outcome.Accepted], v.accepted, s"${c.name} LEDGERS")
    }
    assertEquals(outcomes.count(_._3.isInstanceOf[Outcome.Accepted]), 4)
  }

  recordedTest(
    "refusal-corpora-babbage",
    "the refusal corpora's Babbage cases: the flat LEDGER and LEDGERS, and every one the reference's bytes"
  ) {
    val outcomes = refusals.map(r => (r, everyWay(r.judged), single(r.judged)))
    assertEquals(outcomes.size, 32)
    outcomes.foreach((r, o, seq) =>
      assert(o.isInstanceOf[Outcome.Refused], r.judged.name)
      assert(seq.isInstanceOf[Outcome.Refused], s"${r.judged.name} LEDGERS")
    )
    // at the root every refusal is LEDGER's whole: each is the reference's, byte for byte, those
    // DELEGS refuses among them
    refusals.foreach(r => assertEquals(refusalItem(r.judged), Right(r.reason), r.judged.name))
    val certificates = outcomes.collect {
      case (r, Outcome.Refused(fs), _) if fs.exists {
            case LSeen.Other(PredicateFailure.Certs(_)) => true
            case _                                      => false
          } =>
        r.judged.name.split('/').last
    }
    assertEquals(
      certificates.toSet,
      Set(
        "certs-three-failing",
        "certs-two-failing",
        "deleg-stake-key-registered",
        "deleg-unregistered-delegation",
        "delegs-unknown-pool",
        "mir-signed-intermediate-reserves",
        "mir-signed-intermediate-treasury",
        "pool-retire-unregistered",
        "pool-retirement-wrong-epoch"
      )
    )
  }

  recordedTest(
    "forecast-horizon-corpora",
    "the forecast-horizon corpora's Babbage cases: LEDGERS takes the epoch information unextended (P1)"
  ) {
    val outcomes = horizon.map((j, reason) => (j, reason, everyWay(j), single(j)))
    assertEquals(
      outcomes.map((j, reason, o, seq) =>
        (j.name.split('/').last, reason.isDefined, names(o), names(seq))
      ),
      Vector(
        ("plutus-upper-bound-inside-horizon-babbage", false, Nil, Nil),
        ("plutus-upper-bound-past-horizon-babbage", true, List("UTXO"), List("UTXO")),
        ("plutus-upper-bound-past-horizon-babbage", true, List("UTXO"), List("UTXO"))
      )
    )
    outcomes.foreach { (j, reason, _, _) =>
      reason.foreach(bytes =>
        assertEquals(
          PreConwayFailureCbor
            .applyTxError(ProtocolEra.Babbage, eraFailures(j).toList.toVector.map(flatLOf(j))),
          Right(Some(bytes)),
          j.name
        )
      )
    }
    // the fold under Alonzo's annotation, the epoch information extended from the slot, accepts
    // what Babbage's LEDGERS refuses: the two eras' LEDGERS differ in that alone
    outcomes.collect { case (j, Some(_), _, _) => j }.foreach { j =>
      assert(extendedFold(j), j.name)
    }
  }

  /** The fold of LEDGERS on `j` alone with Alonzo's annotation, the clock extended linearly from
    * the slot: accepted where Babbage's is refused for an end past the horizon.
    */
  private def extendedFold(j: Judged): Boolean =
    val r = ledgersRun
    import RuleT.given
    import r.given
    given ScriptEvaluator[r.F] = r.evaluating(j.ctx.evaluator)
    given Phase2Deferral[r.F, Babbage] = Phase2Deferral.now
    val context = contextOf(j, TxEnv.Validation.All, ReferenceBuild.Release11_1)
    r.judge(j.globals, (startOf(j), govOf(j), Chain.empty), RuleT.Policy.Accumulate)(
      rules.AlonzoLedgers.ledgersThrough[r.F, Babbage](
        ledgersEnv(j),
        Vector(j.typed),
        context,
        j.ctx.verdicts,
        j.ctx.decoder,
        PosixClock.Extended(j.slot, PosixClock.Forecast(context.systemStart, context.epochInfo))
      )
    ) match
      case Right(Right(_)) => true
      case _               => false

  recordedTest(
    "pre-conway-utxo",
    "the pre-Conway UTXO corpus's Babbage bodies: the flat LEDGER and LEDGERS"
  ) {
    assertEquals(measured.size, 17)
    measured.foreach { m =>
      val j = measuredJudged(m)
      everyOutcome(j).foreach((k, o) =>
        assert(names(o).contains("MissingVKeyWitnesses"), s"${m.name} $k: ${names(o)}")
      )
      assert(single(j).isInstanceOf[Outcome.Refused], m.name)
    }
  }

  // ---- crafted cases

  private val network = TestLedger.globals.networkId.wire
  private val pp = TestLedger.params(8)
  private val fee = BigInt(400000)
  private val coin = BigInt(10000000)
  private val script = Credential.ScriptHashObj[Staking](
    right("script hash")(ScriptHash.fromBytes(PreConwayLedgerRun.alwaysHash))
  )

  /** A transaction of the flat body `b`, witnessed by the always-true script, read both ways. */
  private def built(b: xyz.kd5ujc.scarab.ledger.TxBody): BabbageTestKit.Built =
    BabbageTestKit.encode(
      b,
      BabbageTestKit.witnessSet(Vector.empty, native = Vector(PreConwayLedgerRun.alwaysScript))
    )

  private def lockedOutput(c: BigInt): FlatTxOut =
    output(PreConwayLedgerRun.alwaysAddress(network), c)

  /** The first transaction of a crafted case, judged on `known` with the certificate state `cert`
    * makes of the funded one's.
    */
  private def craftedJudged(
      name: String,
      tx: BabbageTestKit.Built,
      known: Map[TxIn, FlatTxOut],
      cert: ShelleyCertState => ShelleyCertState = identity
  ): Judged =
    val ls = Build.funded(Build.nes[Babbage](5, pp), known).es.ls
    Judged(
      name,
      tx.flat,
      tx.tx,
      known,
      pp,
      cert(ls.cert),
      ls.utxo,
      TestLedger.globals,
      TestLedger.env.slot,
      TestLedger.env.clock.getOrElse(fail("no clock")),
      covering(TestLedger.globals)
    )

  private val d = summon[DelegsEra[Babbage]]

  /** The certificate state with the script's account registered, holding `deposit` and `balance`.
    */
  private def withAccount(deposit: BigInt, balance: BigInt)(c: ShelleyCertState): ShelleyCertState =
    val certState = d.certState.flip(c)
    val accountsL = d.c.certDStateL.andThen(
      xyz.kd5ujc.scarab.ledger.state.DState
        .accounts[xyz.kd5ujc.scarab.ledger.state.Accounts[Babbage]]
    )
    d.certState(
      accountsL.modify(accounts =>
        EraAccounts.addToBalanceAccounts[Babbage](
          Map(script -> right("balance")(CompactCoin.fromBigInt(balance))),
          ShelleyEraAccounts.registerShelleyAccount[Babbage](
            script,
            Ptr(BigInt(1), BigInt(0), BigInt(0)),
            right("deposit")(CompactCoin.fromBigInt(deposit)),
            None,
            accounts
          )(using d.a)
        )(using d.a)
      )(certState)
    )

  private def accountOf(o: Outcome) = o match
    case Outcome.Accepted(ls, _) =>
      val accountsL = d.c.certDStateL.andThen(
        xyz.kd5ujc.scarab.ledger.state.DState
          .accounts[xyz.kd5ujc.scarab.ledger.state.Accounts[Babbage]]
      )
      EraAccounts.lookupAccountState[Babbage](script, accountsL.get(ls.cert))(using d.a)
    case other => fail(s"not accepted: $other")

  recordedTest(
    "account-drained-unregistered",
    "an account drained and unregistered at once: DELEGS sees it drained, UTXOW its deposit before"
  ) {
    val (deposit, balance) = (pp.keyDeposit, BigInt(700000))
    val in = TestLedger.txIn(1)
    val tx = built(
      BabbageTestKit
        .flatBody(Vector(in), Vector(lockedOutput(coin + balance + deposit - fee)), fee)
        .copy(
          certificates = Vector(
            Certificate.Unregister(FlatCredential.Script(PreConwayLedgerRun.alwaysHash), None)
          ),
          withdrawals = Map(
            PreConwayLedgerRun.scriptAccount(network) -> xyz.kd5ujc.scarab.ledger.state
              .Coin(balance)
          )
        )
    )
    val j = craftedJudged(
      "drain and unregister",
      tx,
      Map(in -> lockedOutput(coin)),
      withAccount(deposit, balance)
    )
    // accepted every way: DELEGS on the account drained (no balance left), UTXOW refunding the
    // deposit of the account before the transaction (the value conserved)
    everyOutcome(j).foreach((k, o) => assertEquals(names(o), Nil, k.toString))
    assertEquals(accountOf(everyWay(j)), None)
    assertEquals(names(single(j)), Nil)
  }

  recordedTest(
    "sequence-second-transaction",
    "a sequence's second transaction registers an account at its pointer, spending the first's output"
  ) {
    val in = TestLedger.txIn(2)
    val first = built(BabbageTestKit.flatBody(Vector(in), Vector(lockedOutput(coin - fee)), fee))
    val second = built(
      BabbageTestKit
        .flatBody(
          Vector(TxIn(first.flat.body.id, 0)),
          Vector(lockedOutput(coin - fee - fee - pp.keyDeposit)),
          fee
        )
        .copy(certificates =
          Vector(Certificate.Register(FlatCredential.Script(PreConwayLedgerRun.alwaysHash), None))
        )
    )
    val j = craftedJudged("register second", first, Map(in -> lockedOutput(coin)))
    val o = sameSeq(j, Vector(first.flat -> first.tx, second.flat -> second.tx))
    val account = accountOf(o).getOrElse(fail("no account registered"))
    assertEquals(d.a.ptrAccountStateG.get(account), Ptr(j.slot, BigInt(1), BigInt(0)))
    // the second spending an output the first did not make: refused, its failure projected with
    // the second transaction and the UTxO set the first left, both rules alike
    val missingInput = TxIn(first.flat.body.id, 1)
    val lacking = built(
      BabbageTestKit.flatBody(Vector(missingInput), Vector(lockedOutput(coin - fee - fee)), fee)
    )
    sameSeq(j, Vector(first.flat -> first.tx, lacking.flat -> lacking.tx)) match
      case Outcome.Refused(failures) =>
        assert(failures.forall(_.isInstanceOf[LSeen.Utxow]), failures.toString)
      case other => fail(s"not refused: $other")
  }

  private val withdrawn = BigInt(300000)

  /** A V1-context submission the reference accepted with its scripts failing (`IsValid = false`),
    * its body withdrawing from the script's account, which is not registered, and unregistering it,
    * its fee raised by the withdrawal, and the script among its witnesses; with its flag `valid`.
    */
  private def invalidWithCertificate(valid: Option[Boolean]): Judged =
    val (c, _) = v1
      .find((c, v) => v.accepted && !c.tx.isValid)
      .getOrElse(fail("no accepted submission flagged invalid"))
    val account = PreConwayLedgerRun.scriptAccount(network)
    val accountBytes = Bytes(Vector((0xf0 | network).toByte)) ++ PreConwayLedgerRun.alwaysHash
    def arr(ns: Node*): Node = leaf(CborValue.Arr(ns.toVector))
    val unregister = arr(uint(1), arr(uint(1), bytesOf(PreConwayLedgerRun.alwaysHash)))
    val scriptNode = Node(
      right("script")(Cbor.decode(PreConwayLedgerRun.alwaysScript)).value,
      PreConwayLedgerRun.alwaysScript
    )
    withTx(c.name, valid)(
      put(4, arr(unregister))
        .andThen(
          put(5, leaf(CborValue.Map(Vector(bytesOf(accountBytes) -> uint(withdrawn)))))
        )
        .andThen(put(2, uint(c.tx.body.fee + withdrawn))),
      wits = Some(put(1, arr(scriptNode)))
    ).copy(name = s"${c.name} with a certificate ($valid)")
      .tap(j => assertEquals(j.flat.body.withdrawals.keySet, Set(account)))

  recordedTest(
    "transaction-whose-scripts",
    "a transaction whose scripts fail runs no withdrawals and no DELEGS, and pays its collateral"
  ) {
    val j = invalidWithCertificate(None)
    // signed no more, it is refused under every check for its signatures alone; applied again, its
    // scripts not run, it is accepted, its certificate and withdrawal not judged
    val byPolicy = everyOutcome(j).groupMap(_._1._2)(o => names(o._2)).view.mapValues(_.toSet).toMap
    assertEquals(byPolicy(TxEnv.Validation.All), Set(List("InvalidWitnesses")))
    assertEquals(byPolicy(TxEnv.Validation.NonStatic), Set(List.empty[String]))
    val o = same(j, TxEnv.Validation.NonStatic, ReferenceBuild.Release11_1)
    o match
      case Outcome.Accepted(ls, _) =>
        assertEquals(ls.cert, j.cert, "the certificate state")
        j.flat.body.collateral.foreach(in => assert(!ls.utxo.utxo.utxo.toMap.contains(in), s"$in"))
        assertEquals(
          ls.utxo.fees.value,
          j.state.fees.value + j.flat.body.collateral.map(j.known(_).value.coin).sum
        )
      case other => fail(s"not accepted: $other")
  }

  /** The withdrawals' test, DELEGS and UTXOW run in that order, and the root reports what they
    * recorded last first (`Extended.hs:610-622, 708-722`, cardano-ledger f649f975,
    * `Judgment.flatten`): UTXOW's failures, then DELEGS's, then LEDGER's own, as the flat LEDGER
    * reports them.
    */
  recordedTest(
    "certificate-withdrawal-utxow",
    "a certificate's, a withdrawal's and UTXOW's failures together, in the reference's order"
  ) {
    val j = invalidWithCertificate(Some(true))
    // both rules agree every way first
    everyOutcome(j)
    val unregistered = rules.ShelleyDelegsPredFailure.DelplFailure[Babbage](
      rules.ShelleyDelplPredFailure.DelegFailure(
        rules.ShelleyDelegPredFailure.StakeKeyNotRegisteredDELEG(script)
      )
    )
    val missing = Map(PreConwayLedgerRun.scriptAccount(network) -> withdrawn)

    /** The key witnesses UTXOW's `InvalidWitnessesUTXOW` names, matched one family at a time. */
    def invalidKeys(w: rules.UtxowPredFailure[Babbage]): Option[Set[Bytes]] =
      w match
        case rules.BabbageUtxowPredFailure.AlonzoInBabbageUtxowPredFailure(a) =>
          a match
            case rules.AlonzoUtxowPredFailure.ShelleyInAlonzoUtxowPredFailure(sh) =>
              sh match
                case rules.ShelleyUtxowPredFailure.InvalidWitnessesUTXOW(keys) =>
                  Some(keys.toList.toSet)
                case _ => None
            case _ => None
        case _ => None
    def failures(validation: TxEnv.Validation): List[Rec] =
      eraLedger(j, validation, ReferenceBuild.Release11_1) match
        case Right(Left(fs)) => fs.toList
        case other           => fail(s"not refused under $validation: $other")
    def withdrawals(f: Rec): Map[xyz.kd5ujc.scarab.ledger.RewardAccount, BigInt] = f match
      case ShelleyLedgerPredFailure.ShelleyWithdrawalsMissingAccounts(m) =>
        m.map((a, c) => rewardAccount(a) -> c.value)
      case other => fail(s"not the missing withdrawals: $other")
    def delegs(f: Rec): rules.DelegsPredFailure[Babbage] = f match
      case ShelleyLedgerPredFailure.DelegsFailure(d) => d
      case other                                     => fail(s"not DELEGS's: $other")
    def utxow(f: Rec): rules.UtxowPredFailure[Babbage] = f match
      case ShelleyLedgerPredFailure.UtxowFailure(w) => w
      case other                                    => fail(s"not UTXOW's: $other")
    // under every check: UTXOW's signatures (the body edited), then DELEGS's account not
    // registered, then LEDGER's withdrawal of it
    failures(TxEnv.Validation.All) match
      case List(first, second, third) =>
        assertEquals(invalidKeys(utxow(first)), Some(j.flat.witnesses.vkeys.map(_._1).toSet))
        assertEquals(delegs(second), unregistered)
        assertEquals(withdrawals(third), missing)
      case other => fail(s"not three failures: $other")
    // applied again, the signatures not checked: DELEGS's, then LEDGER's
    failures(TxEnv.Validation.NonStatic) match
      case List(first, second) =>
        assertEquals(delegs(first), unregistered)
        assertEquals(withdrawals(second), missing)
      case other => fail(s"not two failures: $other")
  }
