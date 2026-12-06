// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era

import cats.Id
import cats.data.{Chain, NonEmptyChain, NonEmptyList}
import cats.syntax.all.*
import java.nio.file.{Files, Path}
import monocle.{Getter, Lens}
import munit.FunSuite
import scala.collection.immutable.SortedMap
import scala.jdk.CollectionConverters.*
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, Node, Value as CborValue}
import xyz.kd5ujc.scarab.consensus.state.{MirrorState, MirrorStep}
import xyz.kd5ujc.scarab.ledger.{
  Block,
  LedgerFailure,
  PredicateFailure,
  Ptr,
  TestLedger,
  Tx as FlatTx,
  TxEnv,
  TxOut as FlatTxOut,
  Utxo,
  UtxoFailure,
  UtxowFailure,
  Verdicts
}
import xyz.kd5ujc.scarab.ledger.era.EraDelegsRun.DelegsEra
import xyz.kd5ujc.scarab.ledger.era.PreConwayLedgerRun.{Defect, Run, alwaysHash, alwaysScript}
import xyz.kd5ujc.scarab.ledger.era.allegra.AllegraTx
import xyz.kd5ujc.scarab.ledger.era.mary.MaryTx
import xyz.kd5ujc.scarab.ledger.era.rules.{
  AllegraUtxo,
  AllegraUtxoPredFailure,
  InjectLedgerFailure,
  InjectShelleyUtxoFailure,
  LedgerEnv,
  LedgersEnv,
  MaryUtxo,
  MirSigners,
  ShelleyDelegPredFailure,
  ShelleyDelegsPredFailure,
  ShelleyDelplPredFailure,
  ShelleyLedger,
  ShelleyLedgerEvent,
  ShelleyLedgerPredFailure,
  ShelleyLedgers,
  ShelleyLedgersEvent,
  ShelleyLedgersPredFailure,
  ShelleyPoolPredFailure,
  ShelleyPpupPredFailure,
  ShelleyUtxo,
  ShelleyUtxoPredFailure,
  ShelleyUtxowPredFailure,
  UtxoContext,
  UtxoPredFailure
}
import xyz.kd5ujc.scarab.ledger.era.shelley.ShelleyTx
import xyz.kd5ujc.scarab.ledger.rules.{EraNes, Globals, Judge, PreConway, RuleT, Sts, Tick}
import xyz.kd5ujc.scarab.ledger.state.{
  Allegra,
  CertState,
  ChainAccountState,
  CompactCoin,
  Credential,
  EpochNo,
  EraTag,
  GovState as StateGovState,
  KeyHash,
  LedgerState,
  Mary,
  NewEpochState,
  Shelley,
  ShelleyAccountState,
  ShelleyAccounts,
  ShelleyBasedEra,
  ShelleyCertState,
  ShelleyGovState as StoredShelleyGovState,
  SlotNo,
  StakePool,
  Staking,
  TxIx,
  UtxoTables
}
import xyz.kd5ujc.scarab.node.{MirrorSteps, NodeSetup}
import xyz.kd5ujc.scarab.node.mempool.{LocalSubmission, Rejection}
import xyz.kd5ujc.scarab.node.ntc.ReferenceRefusalSuite
import xyz.kd5ujc.scarab.node.ntc.ReferenceRefusalSuite.RefusalEra
import xyz.kd5ujc.scarab.plutus.ScriptDecoder
import xyz.kd5ujc.scarab.protocol.{Era as ProtocolEra, ReferenceBuild, StateLayout}
import xyz.kd5ujc.scarab.storage.haskell.state.{HaskellState, UtxoCodecs}

/** Shelley's LEDGER and LEDGERS (cardano-ledger f649f975: `ledgerTransition`,
  * `Shelley/Rules/Ledger.hs:300-339`, and `ledgersTransition`, `Shelley/Rules/Ledgers.hs:185-211`)
  * for Shelley, Allegra and Mary on the era types whole, each running the era's DELEGS and UTXOW,
  * held to the flat LEDGER and LEDGERS (`rules.ShelleyLedger`, `rules.ShelleyLedgers` at the era)
  * and to the reference's recorded verdicts, under each reference build and both validation
  * policies:
  *
  *   - the era-walking captures (`fixtures/eras`, `fixtures/chain-dep`, the reference's blocks
  *     replayed from genesis by the node's flat rules, which are the oracle here: no ledger state
  *     of the reference is recorded): every block of the era whose state before it is of the era,
  *     the era-typed state threaded from block to block (each block's result, in the node's state
  *     after it, ticked to the next block's slot), the era's LEDGERS on each prefix of the block
  *     giving the flat LEDGERS's state and the whole block the node's state after it; an empty
  *     block leaves the state as it is; the only block not judged, the era's first, holds no
  *     transaction, and no captured block holds more than one, so the threading within a block
  *     rests on the crafted two-transaction case below;
  *   - the era's cases of the refusal corpora with their states, LEDGER at the root where a
  *     submitted transaction is judged, every failure recorded: the same verdict, failures whole
  *     and in order, and state as the flat LEDGER, each refusal under 11.1 with every check the
  *     reference's byte for byte; and LEDGERS on each as a sequence of one, to the first failure;
  *   - crafted cases: DELEGS's and the withdrawals' failures (an account that is not registered, a
  *     withdrawal that does not drain its account) with UTXOW's, in the reference's order; an
  *     account drained, and one drained and deregistered in one transaction, its refund computed
  *     from the certificate state before the transaction; and a registration in the second
  *     transaction of a sequence, at its pointer.
  *
  * The failures are compared as the flat failure each projects to: UTXOW's and UTXO's as
  * `PreAlonzoUtxowSuite` projects them, DELEGS's as `EraDelegsRun` does, LEDGER's own as
  * `AlonzoLedgerSuite` does.
  */
abstract class PreAlonzoLedgerSuite[E <: EraTag](
    refusalEra: RefusalEra,
    protocolEra: ProtocolEra,
    eraName: String,
    counts: Map[String, (Int, Int, Int)]
)(using
    sbe: ShelleyBasedEra[E],
    pre: PreConway[E],
    record: ShelleyGovStateRecord[E],
    govOf: StateGovState[E] =:= StoredShelleyGovState,
    certOf: CertState[E] =:= ShelleyCertState,
    mirOf: MirSigners[E] =:= Set[Bytes],
    utxowOf: xyz.kd5ujc.scarab.ledger.era.rules.UtxowPredFailure[E] =:= ShelleyUtxowPredFailure[E],
    delegsOf: xyz.kd5ujc.scarab.ledger.era.rules.DelegsPredFailure[E] =:=
      ShelleyDelegsPredFailure[
        E
      ],
    delegsEra: DelegsEra[E]
) extends FunSuite
    with xyz.kd5ujc.scarab.ledger.FlatRulesRecorded:
  import PreAlonzoUtxoSuite.{leaf, mismatch, put, rewardAccount, right, uint}

  protected def recordingName: String = s"pre-alonzo-ledger-${eraName.toLowerCase}.jsonl"

  protected type Rec = ShelleyLedgerPredFailure[E]
  protected val ledgerRun: Run[E, Rec, ShelleyLedgerEvent[E]] =
    Run[E, Rec, ShelleyLedgerEvent[E]]
  protected val ledgersRun: Run[E, ShelleyLedgersPredFailure[E], ShelleyLedgersEvent[E]] =
    Run[E, ShelleyLedgersPredFailure[E], ShelleyLedgersEvent[E]]
  protected type LS = (LedgerState[E], ShelleyGovState[E], Chain[ShelleyLedgerEvent[E]])
  protected type LSS = (LedgerState[E], ShelleyGovState[E], Chain[ShelleyLedgersEvent[E]])

  // ---- what differs by era

  /** The era's transaction of `parts`. */
  protected def decode(parts: Block.Transaction): Either[EraTxError, Tx[TxLevel.Top, E]]

  /** The era's injection of Shelley's UTXO failures under `build`. */
  protected def injectShelley(build: ReferenceBuild): InjectShelleyUtxoFailure[E]

  /** The era's witness of the mempool's eras, whose refusal encoder writes its failures. */
  protected def mempoolEra: xyz.kd5ujc.scarab.ledger.era.rules.LedgerMempoolEra[E]

  /** An era failure of UTXO as the flat failure it projects to. */
  protected def projectUtxo(f: UtxoPredFailure[E]): UtxoFailure

  /** The era's LEDGER (`ShelleyLedger.ledgerTransition`) on `tx` at the root, every failure
    * recorded.
    */
  protected def eraLedger(
      globals: Globals,
      start: LS,
      env: LedgerEnv[E],
      tx: Tx[TxLevel.Top, E],
      context: UtxoContext[E],
      verdicts: Verdicts,
      decoder: ScriptDecoder[Id]
  ): Either[Defect, Either[NonEmptyChain[Rec], LS]]

  /** A failure of the era's LEDGER, and each failure of the types below it in it, injected into
    * LEDGER by the era's instance of that type (`InjectRuleFailure "LEDGER"`), named by the type;
    * the types whose injection is a function of the build are left out.
    */
  protected def reinjected(f: Rec): Vector[(String, Rec)]

  /** The era's LEDGERS (`ShelleyLedgers.shelleyLedgersTransition`) on `txs` under `policy`. */
  protected def eraLedgers(
      globals: Globals,
      start: LSS,
      env: LedgersEnv[E],
      txs: Vector[Tx[TxLevel.Top, E]],
      context: UtxoContext[E],
      verdicts: Verdicts,
      decoder: ScriptDecoder[Id],
      policy: RuleT.Policy
  ): Either[Defect, Either[NonEmptyChain[ShelleyLedgersPredFailure[E]], LSS]]

  // ---- a transaction both ways, with the state it is judged on

  /** Where transactions are judged: the ledger state, the chain account, the globals and the slot.
    */
  final case class At(
      name: String,
      state: LedgerState[E],
      account: ChainAccountState,
      globals: Globals,
      slot: BigInt
  ):
    /** The flat rules' environment at `slot`, of the same geometry the era rules ask. */
    def ctx(validation: TxEnv.Validation, build: ReferenceBuild): TxEnv =
      val epoch = globals.epochOf(slot)
      TestLedger.env.copy(
        slot = slot,
        epoch = epoch,
        network = globals.networkId.wire,
        firstSlotNextEpoch = globals.firstSlot(epoch + 1),
        stabilityWindow = globals.stabilityWindow,
        updateQuorum = globals.quorum,
        validation = validation,
        referenceBuild = build
      )

  /** A transaction both ways, with where it is judged. */
  final case class Judged(
      name: String,
      parts: Block.Transaction,
      flat: FlatTx,
      typed: Tx[TxLevel.Top, E],
      state: LedgerState[E],
      account: ChainAccountState,
      globals: Globals,
      slot: BigInt
  ):
    def at: At = At(name, state, account, globals, slot)
    def ctx(validation: TxEnv.Validation, build: ReferenceBuild): TxEnv = at.ctx(validation, build)

  protected def withTx(j: Judged)(
      body: Vector[(Node, Node)] => Vector[(Node, Node)] = identity,
      wits: Vector[(Node, Node)] => Vector[(Node, Node)] = identity
  ): Judged =
    def edited(bytes: Bytes, f: Vector[(Node, Node)] => Vector[(Node, Node)]): Bytes =
      right("decode")(Cbor.decode(bytes)).value match
        case CborValue.Map(fields) =>
          right("re-encode")(Cbor.encode(CborValue.Map(f(fields)), Cbor.Limits.Unbounded))
        case other => fail(s"not a map: $other")
    val parts =
      j.parts.copy(body = edited(j.parts.body, body), witnesses = edited(j.parts.witnesses, wits))
    j.copy(
      name = s"${j.name} edited",
      parts = parts,
      flat = right(s"${j.name} flat")(FlatTx.fromBlock(parts, protocolEra)),
      typed = right(s"${j.name} typed")(decode(parts))
    )

  protected def withCert(j: Judged)(f: ShelleyCertState => ShelleyCertState): Judged =
    j.copy(state = j.state.copy[E](cert = certOf.flip(f(certOf(j.state.cert)))))

  // ---- the era rules

  protected def contextOf(j: At, validation: TxEnv.Validation, build: ReferenceBuild) =
    UtxoContext[E](
      j.globals.networkId,
      j.globals.systemStart,
      BabbageRecorded.covering(j.globals),
      validation,
      injectShelley(build)
    )

  protected def govOf(state: LedgerState[E]): ShelleyGovState[E] =
    right("governance state")(ShelleyGovStateRecord.fromStored[E](govOf(state.utxo.gov)))

  /** The state after `ls`, its governance state `gov` written back to the record `base` holds. */
  private def written(
      base: LedgerState[E],
      ls: LedgerState[E],
      gov: ShelleyGovState[E],
      globals: Globals
  ): LedgerState[E] =
    assertEquals(ls.utxo.gov, base.utxo.gov, "the stored governance state")
    ls.copy[E](utxo =
      ls.utxo.copy[E](gov =
        govOf.flip(ShelleyGovStateRecord.toStored[E](gov, govOf(base.utxo.gov), globals.quorum))
      )
    )

  protected def paramsOf(state: LedgerState[E]): PParams[E] =
    right("parameters")(record.pparams(govOf(state.utxo.gov).curPParams))

  private def ledgersEnv(
      globals: Globals,
      slot: BigInt,
      state: LedgerState[E],
      account: ChainAccountState
  ) =
    LedgersEnv[E](
      slot,
      right("epoch")(EpochNo.fromBigInt(globals.epochOf(slot))),
      paramsOf(state),
      account
    )

  // ---- the failures compared as one type

  /** An era failure of LEDGER as the flat failure the node's refusal encoder writes. */
  protected def flatLOf(f: Rec): PredicateFailure = f match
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

  /** The rule a failure is LEDGER's own, DELEGS's, UTXOW's own or UTXO's. */
  protected enum Kind:
    case Missing, Incomplete, Delegs, Utxow, Utxo

  protected def kindOf(f: PredicateFailure): Kind = f match
    case PredicateFailure.WithdrawalsMissingAccounts(_) => Kind.Missing
    case PredicateFailure.IncompleteWithdrawals(_)      => Kind.Incomplete
    case PredicateFailure.Certs(_)                      => Kind.Delegs
    case PredicateFailure.Utxow(UtxowFailure.Utxo(_))   => Kind.Utxo
    case PredicateFailure.Utxow(_)                      => Kind.Utxow
    case other                                          => fail(s"not a failure of LEDGER: $other")

  // ---- one judgment both ways

  protected enum Outcome:
    case Refused(failures: List[PredicateFailure])
    case Accepted(state: LedgerState[E])

  protected def kinds(o: Outcome): List[Kind] = o match
    case Outcome.Refused(fs) => fs.map(kindOf)
    case Outcome.Accepted(_) => Nil

  private def eraFailures(
      j: Judged,
      validation: TxEnv.Validation,
      build: ReferenceBuild
  ): Either[NonEmptyChain[Rec], LS] =
    eraLedger(
      j.globals,
      (j.state, govOf(j.state), Chain.empty),
      LedgerEnv[E](j.slot, None, TxIx.minBound, paramsOf(j.state), j.account),
      j.typed,
      contextOf(j.at, validation, build),
      j.ctx(validation, build).verdicts,
      j.ctx(validation, build).decoder
    ) match
      case Left(defect)  => fail(s"${j.name}: era defect $defect")
      case Right(judged) => judged

  private def eraOutcome(j: Judged, validation: TxEnv.Validation, build: ReferenceBuild): Outcome =
    eraFailures(j, validation, build) match
      case Left(failures) => Outcome.Refused(failures.toList.map(flatLOf))
      case Right((ls, gov, _)) =>
        Outcome.Accepted(written(j.state, ls, gov, j.globals))

  private def flatOutcome(j: Judged, validation: TxEnv.Validation, build: ReferenceBuild): Outcome =
    PreConwayLedgerRun.flatLedger[E](
      j.globals,
      j.ctx(validation, build),
      j.account,
      j.state,
      j.flat
    ) match
      case RuleT.Outcome.Refused(failures) => Outcome.Refused(failures.toList.map(seen))
      case RuleT.Outcome.Passed(after, _)  => Outcome.Accepted(after.state)
      case other                           => fail(s"${j.name}: flat defect $other")

  /** Two outcomes, the states compared field by field, then whole. */
  private def sameState(what: String, e: Outcome, f: Outcome): Unit = (e, f) match
    case (Outcome.Accepted(es), Outcome.Accepted(fs)) => sameLedgerState(what, es, fs)
    case _                                            => assertEquals(e, f, what)

  protected def sameLedgerState(what: String, es: LedgerState[E], fs: LedgerState[E]): Unit =
    assertEquals(es.utxo.utxo.utxo.toMap, fs.utxo.utxo.utxo.toMap, s"$what: UTxO")
    assertEquals(es.utxo.deposited, fs.utxo.deposited, s"$what: deposits")
    assertEquals(es.utxo.fees, fs.utxo.fees, s"$what: fees")
    assertEquals(es.utxo.instantStake, fs.utxo.instantStake, s"$what: instant stake")
    assertEquals(es.utxo.gov, fs.utxo.gov, s"$what: governance state")
    assertEquals(es.cert, fs.cert, s"$what: certificate state")
    assertEquals(es, fs, s"$what: ledger state")

  protected val builds: Vector[ReferenceBuild] = ReferenceBuild.values.toVector
  protected val policies: Vector[TxEnv.Validation] =
    Vector(TxEnv.Validation.All, TxEnv.Validation.NonStatic)

  /** The era LEDGER's judgment of `j` under `build` and `validation` as the recording holds it: the
    * failures whole and their encoding, or the state after and the events.
    */
  private def eraCell(j: Judged, validation: TxEnv.Validation, build: ReferenceBuild): String =
    eraFailures(j, validation, build) match
      case Left(failures) =>
        FlatRuleCells.refused(failures.toList) + ":" +
          xyz.kd5ujc.scarab.node.ntc.LedgerFailureCbor
            .applyTxError(mempoolEra, failures)
            .fold(FlatRuleCells.value, b => FlatRuleCells.bytes(Some(b)))
      case Right((ls, gov, events)) =>
        FlatRuleCells.admitted(written(j.state, ls, gov, j.globals), events.toList)

  /** LEDGER both ways under every build and both policies; the outcome under each. */
  protected def everyOutcome(j: Judged): Vector[((ReferenceBuild, TxEnv.Validation), Outcome)] =
    val judged = for
      build <- builds
      validation <- policies
    yield
      val era = eraOutcome(j, validation, build)
      sameState(s"${j.name} ($validation, $build)", era, flatOutcome(j, validation, build))
      sameBytes(j, validation, build)
      sameRun(j, validation, build)
      ((build, validation) -> era, eraCell(j, validation, build))
    recordedAs(j.name, judged.map(_._2))
    judged.map(_._1)

  /** The pool's run of the era (`LedgerMempoolRun`, #85) on `j`: `applyTxWithValidation` from the
    * case's state at `mkMempoolEnv` of its slot, its governance state written back into the node's
    * record, under `build` and `validation`: the era LEDGER's failures, or the flat rules' state.
    */
  private def sameRun(j: Judged, validation: TxEnv.Validation, build: ReferenceBuild): Unit =
    val run = mempoolEra.run
    val context = contextOf(j.at, validation, build)
    val globals = j.globals.copy(ledger = j.globals.ledger.copy(referenceBuild = build))
    val judging = xyz.kd5ujc.scarab.ledger.era.rules.LedgerMempoolRun.Judging(
      globals,
      context.netId,
      context.systemStart,
      context.epochInfo,
      j.ctx(validation, build).evaluator,
      j.ctx(validation, build).verdicts,
      j.ctx(validation, build).decoder
    )
    val what = s"${j.name} ($validation, $build): the pool's run"
    val outcome = run.applyTxWithValidation(
      judging,
      run.mkMempoolEnv(j.slot, paramsOf(j.state), j.account),
      j.state,
      j.typed,
      validation
    )
    (outcome, eraFailures(j, validation, build), flatOutcome(j, validation, build)) match
      case (Right(Left(refused)), Left(failures), _) =>
        assertEquals(refused.failures, failures, what)
      case (Right(Right((after, _))), _, Outcome.Accepted(state)) =>
        assertEquals(after, state, what)
      case other => fail(s"$what: $other")

  /** Where both refuse, the era encoder's refusal (`LedgerFailureCbor`) is the flat encoder's
    * (`PreConwayFailureCbor`), byte for byte, the flat one where it has an encoding (#85, the
    * pool's switch to the era rules).
    */
  private def sameBytes(j: Judged, validation: TxEnv.Validation, build: ReferenceBuild): Unit =
    (
      eraFailures(j, validation, build),
      PreConwayLedgerRun
        .flatLedger[E](j.globals, j.ctx(validation, build), j.account, j.state, j.flat)
    ) match
      case (Left(eraFails), RuleT.Outcome.Refused(flatFails)) =>
        xyz.kd5ujc.scarab.node.ntc.PreConwayFailureCbor
          .applyTxError(protocolEra, flatFails.toList.toVector) match
          case Right(Some(flat)) =>
            assertEquals(
              xyz.kd5ujc.scarab.node.ntc.LedgerFailureCbor
                .applyTxError(mempoolEra, eraFails)
                .map(_.hex),
              Right(flat.hex),
              s"${j.name} ($validation, $build): the era's bytes"
            )
          case _ => ()
      case _ => ()

  /** The outcome under 11.1 and `All`, held to the flat rule's under every build and policy. */
  protected def everyWay(j: Judged): Outcome = everyOutcome(j).head._2

  // ---- LEDGERS both ways

  private def eraSeqJudged(
      j: At,
      txs: Vector[Tx[TxLevel.Top, E]],
      validation: TxEnv.Validation,
      build: ReferenceBuild,
      policy: RuleT.Policy
  ): Either[NonEmptyChain[ShelleyLedgersPredFailure[E]], LSS] =
    eraLedgers(
      j.globals,
      (j.state, govOf(j.state), Chain.empty),
      ledgersEnv(j.globals, j.slot, j.state, j.account),
      txs,
      contextOf(j, validation, build),
      j.ctx(validation, build).verdicts,
      j.ctx(validation, build).decoder,
      policy
    ) match
      case Left(defect)  => fail(s"${j.name}: era defect $defect")
      case Right(judged) => judged

  private def eraSeq(
      j: At,
      txs: Vector[Tx[TxLevel.Top, E]],
      validation: TxEnv.Validation,
      build: ReferenceBuild,
      policy: RuleT.Policy
  ): Outcome =
    eraSeqJudged(j, txs, validation, build, policy) match
      case Left(failures) =>
        Outcome.Refused(failures.toList.map { case ShelleyLedgersPredFailure.LedgerFailure(l) =>
          flatLOf(ledgerOf(l))
        })
      case Right((ls, gov, _)) => Outcome.Accepted(written(j.state, ls, gov, j.globals))

  /** LEDGERS's judgment as the recording holds it: the failures whole, or the state after and the
    * events.
    */
  private def eraSeqCell(
      j: At,
      txs: Vector[Tx[TxLevel.Top, E]],
      validation: TxEnv.Validation,
      build: ReferenceBuild,
      policy: RuleT.Policy
  ): String =
    eraSeqJudged(j, txs, validation, build, policy) match
      case Left(failures) => FlatRuleCells.refused(failures.toList)
      case Right((ls, gov, events)) =>
        FlatRuleCells.admitted(written(j.state, ls, gov, j.globals), events.toList)

  private def ledgerOf(l: xyz.kd5ujc.scarab.ledger.era.rules.LedgerPredFailure[E]): Rec =
    ledgerEvidence(l)

  /** `LedgerPredFailure[E]` is Shelley's at the era. */
  protected def ledgerEvidence: xyz.kd5ujc.scarab.ledger.era.rules.LedgerPredFailure[E] =:= Rec

  private def flatSeq(
      j: At,
      txs: Vector[FlatTx],
      validation: TxEnv.Validation,
      build: ReferenceBuild
  ): Outcome =
    PreConwayLedgerRun
      .flatLedgers[E](j.globals, j.ctx(validation, build), j.account, j.state, txs) match
      case Left(LedgerFailure.Rejected(_, failures)) =>
        Outcome.Refused(failures.toList.map(seen))
      case Left(other)  => fail(s"${j.name}: flat defect $other")
      case Right(after) => Outcome.Accepted(after.state)

  /** LEDGERS both ways on `txs` from `j` 's state, under every build and both policies, the era's
    * under `policy`; the outcome under each.
    */
  protected def everySeq(
      j: At,
      txs: Vector[(FlatTx, Tx[TxLevel.Top, E])],
      policy: RuleT.Policy
  ): Vector[Outcome] =
    val judged = for
      build <- builds
      validation <- policies
    yield
      val era = eraSeq(j, txs.map(_._2), validation, build, policy)
      sameState(
        s"${j.name} LEDGERS of ${txs.size} ($validation, $build)",
        era,
        flatSeq(j, txs.map(_._1), validation, build)
      )
      (era, eraSeqCell(j, txs.map(_._2), validation, build, policy))
    recordedAs(s"${j.name} LEDGERS of ${txs.size} $policy", judged.map(_._2))
    judged.map(_._1)

  // ---- the recorded cases

  final case class Recorded(judged: Judged, reason: Bytes)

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
            ticked.es.ls,
            ticked.es.chainAccount,
            globals,
            slot
          ),
          rc.reason
        )
      }
    }

  protected def recordedNamed(label: String): Judged =
    recorded
      .map(_.judged)
      .find(_.name.endsWith(s"/$label"))
      .getOrElse(fail(s"no recorded case $label"))

  /** The reference's encoding of the era LEDGER's refusal of `j` under 11.1 with every check. */
  private def refusalItem(j: Judged): Either[LocalSubmission.NoReply, Bytes] =
    eraFailures(j, TxEnv.Validation.All, ReferenceBuild.Release11_1) match
      case Left(failures) =>
        xyz.kd5ujc.scarab.node.ntc.FlatRefusal.reasonItem(
          Rejection.Ledger(LedgerFailure.Rejected(j.flat.body.id, failures.map(flatLOf))),
          Some(protocolEra)
        )
      case Right(_) => fail(s"${j.name}: not refused")

  recordedTest(
    "corpora",
    s"$eraName: the refusal corpora's cases at LEDGER, the flat LEDGER and LEDGERS, and the reference's bytes"
  ) {
    assertEquals(recorded.size, 8)
    recorded.foreach { r =>
      val o = everyWay(r.judged)
      assert(o.isInstanceOf[Outcome.Refused], s"${r.judged.name}: $o")
      // the era LEDGER's failures, every one recorded, are the reference's refusal byte for byte,
      // through the flat encoder and through the era's (`LedgerFailureCbor`), the pool's since #85
      assertEquals(refusalItem(r.judged), Right(r.reason), r.judged.name)
      eraFailures(r.judged, TxEnv.Validation.All, ReferenceBuild.Release11_1) match
        case Left(failures) =>
          assertEquals(
            LocalSubmission.reasonItem(
              Rejection.EarlierRefused(
                r.judged.flat.body.id,
                xyz.kd5ujc.scarab.node.mempool.EarlierRefusal(mempoolEra, failures)
              ),
              Some(protocolEra)
            ),
            Right(r.reason),
            s"${r.judged.name}: the era's encoder"
          )
        case Right(_) => fail(s"${r.judged.name}: not refused")
      // LEDGERS on it alone: to its first failure, as the flat LEDGERS raises it
      everySeq(r.judged.at, Vector(r.judged.flat -> r.judged.typed), RuleT.Policy.FirstFailure)
        .foreach {
          case Outcome.Refused(fs) => assertEquals(fs.size, 1, r.judged.name)
          case other               => fail(s"${r.judged.name}: LEDGERS accepted: $other")
        }
    }
  }

  /** The era's injections into LEDGER held to the recorded refusals: each failure of the corpora's
    * refusals, and each failure inside it of a type LEDGER injects, injected anew is the failure
    * the rule reported, whose encoding is the reference's bytes (above).
    */
  test(s"$eraName: the injections into LEDGER give the recorded refusals' failures") {
    val injected = recorded.flatMap { r =>
      eraFailures(r.judged, TxEnv.Validation.All, ReferenceBuild.Release11_1) match
        case Left(failures) =>
          failures.toList.flatMap(f =>
            reinjected(f).map((name, g) =>
              assertEquals(g, f, s"${r.judged.name} $name")
              name
            )
          )
        case Right(_) => fail(s"${r.judged.name}: not refused")
    }
    assertEquals(
      Set("ShelleyUtxowPredFailure", "ShelleyDelegsPredFailure", "ShelleyDelplPredFailure")
        .diff(injected.toSet),
      Set.empty[String],
      s"the types the corpora reach: ${injected.groupMapReduce(identity)(_ => 1)(_ + _)}"
    )
  }

  // ---- crafted cases

  /** A key hash of `b` repeated, as a staking credential. */
  private def stakeKey(b: Int): Credential[Staking] =
    Credential.KeyHashObj(
      right("key")(KeyHash.fromBytes[Staking](Bytes(Vector.fill(28)(b.toByte))))
    )

  /** The reward account of the key of `b`, on the case's network, as the body's bytes. */
  private def accountBytes(j: Judged, b: Int): Bytes =
    Bytes(Vector((0xe0 | j.globals.networkId.wire).toByte)) ++ Bytes(Vector.fill(28)(b.toByte))

  private def bytesOf(b: Bytes): Node = leaf(CborValue.ByteString(b))
  private def arr(ns: Node*): Node = leaf(CborValue.Arr(ns.toVector))
  private def mapOf(kvs: (Node, Node)*): Node = leaf(CborValue.Map(kvs.toVector))

  /** `j` with the account of the key of `b` registered, its balance `balance`. */
  private def registered(j: Judged, b: Int, balance: Long): Judged =
    withCert(j) { cs =>
      val accounts = cs.dState.accounts
      val ptr = Ptr(0, 0, BigInt(accounts.states.size + 1000))
      val account = ShelleyAccountState(
        ptr,
        CompactCoin.fromUnsigned(balance),
        CompactCoin.fromUnsigned(2000000L),
        None
      )
      cs.copy(dState =
        cs.dState.copy(accounts =
          ShelleyAccounts(
            accounts.states.updated(stakeKey(b), account),
            accounts.ptrs.updated(ptr, stakeKey(b))
          )
        )
      )
    }

  /** A recorded case UTXO accepts and UTXOW refuses for a missing key witness alone. */
  private def payment: Judged = recordedNamed("missing-witness")

  /** LEDGER's three parts run in the reference's order, the withdrawals' test, DELEGS, UTXOW, and
    * the root reports what they recorded last first (`Extended.hs:610-622, 708-722`, cardano-ledger
    * f649f975, `Judgment.flatten`): UTXOW's failures, then DELEGS's, then LEDGER's own, the
    * incomplete withdrawals before the missing accounts.
    */
  recordedTest(
    "order",
    s"$eraName: DELEGS's and the withdrawals' failures with UTXOW's, in the reference's order"
  ) {
    def afterUtxow(o: Outcome): List[Kind] =
      kinds(o).dropWhile(k => k == Kind.Utxow || k == Kind.Utxo)
    // a deregistration of a key never registered (`[1, [0, hash]]`): DELEG's refusal, with UTXOW's
    val deregistration = arr(uint(1), arr(uint(0), bytesOf(Bytes(Vector.fill(28)(9.toByte)))))
    val delegsToo = withTx(payment)(body = put(4, arr(deregistration)))
    val delegsOutcome = everyWay(delegsToo)
    assert(kinds(delegsOutcome).contains(Kind.Utxow), delegsOutcome.toString)
    assertEquals(afterUtxow(delegsOutcome), List(Kind.Delegs), delegsOutcome.toString)
    // with a withdrawal from an account not registered and one from a registered account that
    // does not drain it: LEDGER's own two failures, recorded before DELEGS ran
    val withdrawn = withTx(registered(delegsToo, 5, 7L))(body =
      put(
        5,
        mapOf(
          bytesOf(accountBytes(delegsToo, 4)) -> uint(1),
          bytesOf(accountBytes(delegsToo, 5)) -> uint(3)
        )
      ).andThen(put(4, arr(deregistration)))
    )
    val all = everyWay(withdrawn)
    assertEquals(
      afterUtxow(all),
      List(Kind.Delegs, Kind.Incomplete, Kind.Missing),
      all.toString
    )
  }

  /** The payment with the key witnesses it lacks no longer needed: its spent outputs' addresses
    * made those of its key witness, as `PreAlonzoUtxowSuite` makes them.
    */
  private def signed: Judged =
    val base = payment
    val signer = base.flat.witnesses.vkeys.headOption.getOrElse(fail("no key witness"))._1
    val hash = base.ctx(TxEnv.Validation.All, ReferenceBuild.Release11_1).verdicts.keyHash(signer)
    val known = base.state.utxo.utxo.utxo.toMap.map { (in, out) =>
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
      state =
        base.state.copy[E](utxo = base.state.utxo.copy[E](utxo = UtxoTables(Utxo.fromMap(known))))
    )

  /** The always-true script's account registered with 7 on the signed payment's state, and the
    * payment withdrawing all of it, its fee raised by as much, the script witnessing the
    * withdrawal: the account's credential, the state it is registered in, the script, and the case.
    */
  protected def drainedCase: (Credential[Staking], Judged, Node, Judged) =
    val network = signed.globals.networkId.wire
    val credential: Credential[Staking] = Credential.ScriptHashObj(
      right("script hash")(xyz.kd5ujc.scarab.ledger.state.ScriptHash.fromBytes(alwaysHash))
    )
    val base = withCert(signed) { cs =>
      val accounts = cs.dState.accounts
      val ptr = Ptr(0, 0, BigInt(accounts.states.size + 1000))
      cs.copy(dState =
        cs.dState.copy(accounts =
          ShelleyAccounts(
            accounts.states.updated(
              credential,
              ShelleyAccountState(
                ptr,
                CompactCoin.fromUnsigned(7L),
                CompactCoin.fromUnsigned(2000000L),
                None
              )
            ),
            accounts.ptrs.updated(ptr, credential)
          )
        )
      )
    }
    val script = right("script")(Cbor.decode(alwaysScript))
    val drained = withTx(base)(
      body = put(5, mapOf(bytesOf(Bytes(Vector((0xf0 | network).toByte)) ++ alwaysHash) -> uint(7)))
        .andThen(put(2, uint(base.flat.body.fee + 7))),
      wits = put(1, arr(script))
    )
    (credential, base, script, drained)

  recordedTest(
    "drained",
    s"$eraName: the payment signed is accepted, and a withdrawal that drains its account"
  ) {
    assertEquals(
      everyOutcome(signed).map(_._2).collect { case Outcome.Refused(fs) => fs },
      Vector.empty
    )
    // the always-true script's account registered with 7, all of it withdrawn, the fee raised by
    // as much, the script witnessing the withdrawal: accepted where the signature is not checked
    // (the body edited), the account drained and the fee taken
    val (credential, base, script, drained) = drainedCase
    val network = signed.globals.networkId.wire
    everyOutcome(drained).foreach {
      case ((_, TxEnv.Validation.NonStatic), Outcome.Accepted(after)) =>
        val account = certOf(after.cert).dState.accounts.states.get(credential)
        assertEquals(account.map(_.balance.toBigInt), Some(BigInt(0)), drained.name)
        assertEquals(after.utxo.fees.value, base.state.utxo.fees.value + base.flat.body.fee + 7)
      case ((_, TxEnv.Validation.NonStatic), refused) => fail(s"refused: $refused")
      case ((_, TxEnv.Validation.All), o) =>
        assertEquals(kinds(o), List(Kind.Utxow), o.toString)
    }
    // drained and deregistered in one transaction (`[1, [1, hash]]`), its deposit paid into the pot
    // and refunded, the fee raised by the refund too: UTXOW's refund is computed from the
    // certificate state before the transaction (`UtxoEnv slot pp certState`,
    // `Shelley/Rules/Ledger.hs:335`, cardano-ledger f649f975), where the account is still
    // registered, not from the one DELEGS leaves
    val deposit = govOf(signed.state.utxo.gov).curPParams.keyDeposit
    val registeredBase = withCert(base) { cs =>
      val accounts = cs.dState.accounts
      cs.copy(dState =
        cs.dState.copy(accounts =
          accounts.copy(states =
            accounts.states.updatedWith(credential)(
              _.map(_.copy(deposit = CompactCoin.fromUnsigned(deposit.toLong)))
            )
          )
        )
      )
    }
    val paid = registeredBase.copy(state =
      registeredBase.state.copy[E](utxo =
        registeredBase.state.utxo.copy[E](deposited =
          xyz.kd5ujc.scarab.ledger.state.Coin(registeredBase.state.utxo.deposited.value + deposit)
        )
      )
    )
    val deregistration = arr(uint(1), arr(uint(1), bytesOf(alwaysHash)))
    val unregistered = withTx(paid)(
      body = put(5, mapOf(bytesOf(Bytes(Vector((0xf0 | network).toByte)) ++ alwaysHash) -> uint(7)))
        .andThen(put(4, arr(deregistration)))
        .andThen(put(2, uint(paid.flat.body.fee + 7 + deposit))),
      wits = put(1, arr(script))
    )
    everyOutcome(unregistered).foreach {
      case ((_, TxEnv.Validation.NonStatic), Outcome.Accepted(after)) =>
        assertEquals(certOf(after.cert).dState.accounts.states.get(credential), None)
        assertEquals(after.utxo.deposited, signed.state.utxo.deposited, unregistered.name)
        assertEquals(
          after.utxo.fees.value,
          paid.state.utxo.fees.value + paid.flat.body.fee + 7 + deposit
        )
      case ((_, TxEnv.Validation.NonStatic), refused) => fail(s"refused: $refused")
      case ((_, TxEnv.Validation.All), o) =>
        assertEquals(kinds(o), List(Kind.Utxow), o.toString)
    }
  }

  /** DELEGS's environment holds the transaction's index in its block (`DelegsEnv slot curEpochNo
    * txIx`, `Shelley/Rules/Ledger.hs:327`, cardano-ledger f649f975), which LEDGERS numbers (`zip
    * [minBound ..]`, `Ledgers.hs:210`) and a registration's pointer records.
    */
  recordedTest(
    "pointer",
    s"$eraName: a registration in the second transaction of a block, at its pointer"
  ) {
    val s = signed
    val address = s.flat.body.inputs.headOption
      .flatMap(s.state.utxo.utxo.utxo.toMap.get)
      .getOrElse(fail("no spent output"))
      .address
      .raw
    val total = s.flat.body.outputs.map(_.value.coin).sum
    // the first pays all its outputs' value to the address its inputs were at
    val first = withTx(s)(body = put(1, arr(arr(bytesOf(address), uint(total)))))
    // the second spends it, registers a key, and pays the rest back
    val deposit = govOf(s.state.utxo.gov).curPParams.keyDeposit
    val fee = first.flat.body.fee + 1000
    val registration = arr(uint(0), arr(uint(0), bytesOf(Bytes(Vector.fill(28)(11.toByte)))))
    val second = withTx(first)(body =
      put(0, arr(arr(bytesOf(first.flat.body.id), uint(0))))
        .andThen(put(1, arr(arr(bytesOf(address), uint(total - fee - deposit)))))
        .andThen(put(2, uint(fee)))
        .andThen(put(4, arr(registration)))
    )
    // to the first failure, as the flat LEDGERS raises it: the signatures of the edited bodies are
    // checked only under `All`
    val outcomes =
      everySeq(s.at, Vector(first, second).map(j => j.flat -> j.typed), RuleT.Policy.FirstFailure)
    val accepted = outcomes.collect { case Outcome.Accepted(after) => after }
    assertEquals(accepted.size, builds.size, outcomes.toString)
    accepted.foreach { after =>
      assertEquals(
        certOf(after.cert).dState.accounts.states.get(stakeKey(11)).map(_.ptr),
        Some(Ptr(s.slot, 1, 0))
      )
    }
  }

  // ---- the era-walking captures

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

  final case class Captured(
      block: Int,
      slot: BigInt,
      ticked: NewEpochState[E],
      after: NewEpochState[E],
      txs: Vector[Block.Transaction]
  )

  /** The capture in `dir` replayed: its globals, the transactions of the era's blocks not judged,
    * and each block judged with its states.
    */
  private def capture(dir: String): (Globals, Int, Int, Vector[Captured]) =
    val setup =
      right(dir)(NodeSetup.fromDirectory(ReferenceBuild.Release11_1)(Path.of(dir, "genesis")))
    val globals = Globals(setup.globals, setup.geometry)
    val (_, ofEra, unjudged, judged) =
      lines(Path.of(dir, "blocks.hex")).zipWithIndex.foldLeft(
        (setup.mirrorStart, 0, 0, Vector.empty[Captured])
      ) { case ((state, n, u, acc), (raw, i)) =>
        val block = right(s"$dir block $i")(Block.decode(raw, setup.geometry.byron.epochSlots))
        val next = right(s"$dir block $i")(MirrorSteps.block(setup, state, block.header, raw))
        block match
          case b: Block.Shelley if b.era == protocolEra =>
            val slot = right("slot")(SlotNo.fromBigInt(b.header.slot))
            val kept = for
              before <- nesOf(state)
              after <- nesOf(next)
            yield Captured(
              i,
              b.header.slot,
              right(s"$dir block $i tick")(Sts(Tick.sts[E])(globals, (), before, slot)),
              after,
              b.transactions
            )
            (next, n + 1, u + kept.fold(b.transactions.size)(_ => 0), acc ++ kept)
          case _ => (next, n, u, acc)
      }
    (globals, ofEra, unjudged, judged)

  private lazy val captures: Vector[(String, (Globals, Int, Int, Vector[Captured]))] =
    Vector("fixtures/eras", "fixtures/chain-dep").map(dir => dir -> capture(dir))

  recordedTest(
    "captures",
    s"$eraName: the captures' blocks, each transaction in sequence, as the flat LEDGERS and the node"
  ) {
    captures.foreach { case (dir, (globals, ofEra, unjudged, judged)) =>
      assertEquals(
        (ofEra, judged.size, judged.map(_.txs.size).sum),
        counts(dir),
        s"$dir: blocks of the era, judged, and their transactions"
      )
      assertEquals(unjudged, 0, s"$dir: the transactions of the era's blocks not judged")
      // the era-typed state threaded from block to block: each block's typed result, in the node's
      // state after it, ticked to the next block's slot by the node's TICK
      val _ = judged.foldLeft(Option.empty[NewEpochState[E]]) { (typedBefore, c) =>
        val ticked = typedBefore.fold(c.ticked)(nes =>
          right(s"$dir block ${c.block} tick")(
            Sts(Tick.sts[E])(globals, (), nes, right("slot")(SlotNo.fromBigInt(c.slot)))
          )
        )
        val ls = ticked.es.ls
        val txs = c.txs.zipWithIndex.map { (t, i) =>
          (
            right(s"$dir block ${c.block} tx $i flat")(FlatTx.fromBlock(t, protocolEra)),
            right(s"$dir block ${c.block} tx $i typed")(decode(t))
          )
        }
        val j = At(s"$dir block ${c.block}", ls, ticked.es.chainAccount, globals, c.slot)
        // the state after each transaction: LEDGERS on each prefix, both ways
        val afterBlock = (0 to txs.size).map { n =>
          everySeq(j.copy(name = s"${j.name} first $n"), txs.take(n), RuleT.Policy.Accumulate)
            .map {
              case Outcome.Accepted(after) =>
                if n == 0 then sameLedgerState(s"${j.name}: the empty block", after, ls)
                if n == txs.size then
                  // the node's state after the block, its UTxO set compared as a map
                  val node = c.after.es.ls
                  assertEquals(after.utxo.utxo.utxo.toMap, node.utxo.utxo.utxo.toMap, j.name)
                  assertEquals(after.copy[E](utxo = after.utxo.copy(utxo = node.utxo.utxo)), node)
                after
              case refused => fail(s"${j.name} first $n: refused $refused")
            }
        }.last
        afterBlock.headOption.map(after => NewEpochState.ledger[E].replace(after)(c.after))
      }
    }
  }

/** Shelley's LEDGER and LEDGERS at Shelley. */
class ShelleyEraLedgerSuite
    extends PreAlonzoLedgerSuite[Shelley](
      RefusalEra.Shelley,
      ProtocolEra.Shelley,
      "Shelley",
      Map("fixtures/eras" -> (100, 99, 2), "fixtures/chain-dep" -> (100, 99, 2))
    ):
  import PreAlonzoUtxoSuite.{flatPpupOf, flatShelleyOf}

  protected def mempoolEra: xyz.kd5ujc.scarab.ledger.era.rules.LedgerMempoolEra[Shelley] =
    xyz.kd5ujc.scarab.ledger.era.rules.LedgerMempoolEra.SShelley
  protected def decode(parts: Block.Transaction): Either[EraTxError, Tx[TxLevel.Top, Shelley]] =
    ShelleyTx.decode(parts, StateLayout.Node11_1)
  protected def injectShelley(build: ReferenceBuild): InjectShelleyUtxoFailure[Shelley] =
    ShelleyUtxo.injectShelleyFailure(build)
  protected def projectUtxo(f: UtxoPredFailure[Shelley]): UtxoFailure =
    flatShelleyOf[Shelley](f)(flatPpupOf[Shelley])
  protected def reinjected(f: Rec): Vector[(String, Rec)] =
    def inj[A](x: A)(using i: InjectLedgerFailure[A, Shelley]): Rec = i.injectFailure(x)
    f match
      case ShelleyLedgerPredFailure.UtxowFailure(w) =>
        val utxow = ("ShelleyUtxowPredFailure", inj[ShelleyUtxowPredFailure[Shelley]](w))
        w match
          case ShelleyUtxowPredFailure.UtxoFailure(u) =>
            val utxo = ("ShelleyUtxoPredFailure", inj[ShelleyUtxoPredFailure[Shelley]](u))
            u match
              case ShelleyUtxoPredFailure.UpdateFailure(p) =>
                Vector(
                  utxow,
                  utxo,
                  ("ShelleyPpupPredFailure", inj[ShelleyPpupPredFailure[Shelley]](p))
                )
              case _ => Vector(utxow, utxo)
          case _ => Vector(utxow)
      case ShelleyLedgerPredFailure.DelegsFailure(d) =>
        val delegs = ("ShelleyDelegsPredFailure", inj[ShelleyDelegsPredFailure[Shelley]](d))
        d match
          case ShelleyDelegsPredFailure.DelplFailure(p) =>
            val delpl = ("ShelleyDelplPredFailure", inj[ShelleyDelplPredFailure[Shelley]](p))
            p match
              case ShelleyDelplPredFailure.DelegFailure(g) =>
                Vector(
                  delegs,
                  delpl,
                  ("ShelleyDelegPredFailure", inj[ShelleyDelegPredFailure[Shelley]](g))
                )
              case ShelleyDelplPredFailure.PoolFailure(pl) =>
                Vector(
                  delegs,
                  delpl,
                  ("ShelleyPoolPredFailure", inj[ShelleyPoolPredFailure[Shelley]](pl))
                )
      case other =>
        Vector(("ShelleyLedgerPredFailure", inj[ShelleyLedgerPredFailure[Shelley]](other)))

  protected def ledgerEvidence: xyz.kd5ujc.scarab.ledger.era.rules.LedgerPredFailure[Shelley] =:=
    Rec = summon

  protected def eraLedger(
      globals: Globals,
      start: LS,
      env: LedgerEnv[Shelley],
      tx: Tx[TxLevel.Top, Shelley],
      context: UtxoContext[Shelley],
      verdicts: Verdicts,
      decoder: ScriptDecoder[Id]
  ): Either[Defect, Either[NonEmptyChain[Rec], LS]] =
    val r = ledgerRun
    import RuleT.given
    import r.given
    r.judge(globals, start, RuleT.Policy.Accumulate)(
      ShelleyLedger.ledgerTransition[r.F, Shelley](env, tx, context, verdicts, decoder)
    )

  protected def eraLedgers(
      globals: Globals,
      start: LSS,
      env: LedgersEnv[Shelley],
      txs: Vector[Tx[TxLevel.Top, Shelley]],
      context: UtxoContext[Shelley],
      verdicts: Verdicts,
      decoder: ScriptDecoder[Id],
      policy: RuleT.Policy
  ): Either[Defect, Either[NonEmptyChain[ShelleyLedgersPredFailure[Shelley]], LSS]] =
    val r = ledgersRun
    import RuleT.given
    import r.given
    r.judge(globals, start, policy)(
      ShelleyLedgers.shelleyLedgersTransition[r.F, Shelley](env, txs, context, verdicts, decoder)
    )

  /** Under `ValidateNone` no predicate is checked (`Extended.hs:703-709`, cardano-ledger f649f975),
    * the withdrawals' test among them (`failOnNonEmptyMap`), while the withdrawn accounts are
    * drained all the same: the balances the test reads, counted through the accounts' class, are
    * read when checked and not otherwise.
    */
  test(
    "Shelley: under ValidateNone the withdrawals' test reads no balance, and the account drains"
  ) {
    val (credential, _, _, drained) = drainedCase
    val reads = new java.util.concurrent.atomic.AtomicInteger(0)
    val underlying = EraAccounts.shelley
    val counting: ShelleyEraAccounts[Shelley] = new ShelleyEraAccounts[Shelley]:
      override def addAccountState(
          c: Credential[Staking],
          state: ShelleyAccountState,
          accounts: ShelleyAccounts
      ): ShelleyAccounts = underlying.addAccountState(c, state, accounts)
      override val accountsMapL
          : Lens[ShelleyAccounts, SortedMap[Credential[Staking], ShelleyAccountState]] =
        underlying.accountsMapL
      override val balanceAccountStateL: Lens[ShelleyAccountState, CompactCoin] =
        Lens[ShelleyAccountState, CompactCoin] { s =>
          reads.incrementAndGet()
          underlying.balanceAccountStateL.get(s)
        }(b => underlying.balanceAccountStateL.replace(b))
      override val depositAccountStateL: Lens[ShelleyAccountState, CompactCoin] =
        underlying.depositAccountStateL
      override val stakePoolDelegationAccountStateL
          : Lens[ShelleyAccountState, Option[KeyHash[StakePool]]] =
        underlying.stakePoolDelegationAccountStateL
      override def unregisterAccount(
          c: Credential[Staking],
          accounts: ShelleyAccounts
      ): (Option[ShelleyAccountState], ShelleyAccounts) = underlying.unregisterAccount(c, accounts)
      override def mkShelleyAccountState(ptr: Ptr, deposit: CompactCoin): ShelleyAccountState =
        underlying.mkShelleyAccountState(ptr, deposit)
      override private[era] val accountsPtrsMapL
          : Lens[ShelleyAccounts, SortedMap[Ptr, Credential[Staking]]] =
        underlying.accountsPtrsMapL
      override val ptrAccountStateG: Getter[ShelleyAccountState, Ptr] = underlying.ptrAccountStateG
    val ctx = drained.ctx(TxEnv.Validation.All, ReferenceBuild.Release11_1)
    val env = LedgerEnv[Shelley](
      drained.slot,
      None,
      TxIx.minBound,
      paramsOf(drained.state),
      drained.account
    )
    val context = contextOf(drained.at, TxEnv.Validation.All, ReferenceBuild.Release11_1)
    val start: LS = (drained.state, govOf(drained.state), Chain.empty)
    val r = ledgerRun
    import RuleT.given
    import r.given
    given ShelleyEraAccounts[Shelley] = counting
    // checked: the test reads the withdrawn account's balance (and the edited body's signature
    // fails)
    val checked = r.judge(drained.globals, start, RuleT.Policy.Accumulate)(
      ShelleyLedger
        .ledgerTransition[r.F, Shelley](env, drained.typed, context, ctx.verdicts, ctx.decoder)
    )
    assert(checked.exists(_.isLeft), checked.toString)
    assert(reads.get > 0, "the balances read when checked")
    reads.set(0)
    val unchecked =
      given Judge[r.F, Rec] = Judge.validateNone[r.F, Rec]
      r.judge(drained.globals, start, RuleT.Policy.Accumulate)(
        ShelleyLedger
          .ledgerTransition[r.F, Shelley](env, drained.typed, context, ctx.verdicts, ctx.decoder)
      )
    assertEquals(reads.get, 0, "the balances read under ValidateNone")
    unchecked match
      case Right(Right((after, _, _))) =>
        assertEquals(
          after.cert.dState.accounts.states.get(credential).map(_.balance.toBigInt),
          Some(BigInt(0))
        )
      case other => fail(s"not accepted under ValidateNone: $other")
  }

/** Shelley's LEDGER and LEDGERS at Allegra. */
class AllegraEraLedgerSuite
    extends PreAlonzoLedgerSuite[Allegra](
      RefusalEra.Allegra,
      ProtocolEra.Allegra,
      "Allegra",
      Map("fixtures/eras" -> (100, 99, 1), "fixtures/chain-dep" -> (100, 99, 1))
    ):
  import PreAlonzoUtxoSuite.{flatAllegraOf, flatPpupOf}

  protected def mempoolEra: xyz.kd5ujc.scarab.ledger.era.rules.LedgerMempoolEra[Allegra] =
    xyz.kd5ujc.scarab.ledger.era.rules.LedgerMempoolEra.SAllegra
  protected def decode(parts: Block.Transaction): Either[EraTxError, Tx[TxLevel.Top, Allegra]] =
    AllegraTx.decode(parts, StateLayout.Node11_1)
  protected def injectShelley(build: ReferenceBuild): InjectShelleyUtxoFailure[Allegra] =
    AllegraUtxo.injectShelleyFailure(build)
  protected def projectUtxo(f: UtxoPredFailure[Allegra]): UtxoFailure =
    flatAllegraOf[Allegra](f)(flatPpupOf[Allegra])
  protected def reinjected(f: Rec): Vector[(String, Rec)] =
    def inj[A](x: A)(using i: InjectLedgerFailure[A, Allegra]): Rec = i.injectFailure(x)
    f match
      case ShelleyLedgerPredFailure.UtxowFailure(w) =>
        val utxow = ("ShelleyUtxowPredFailure", inj[ShelleyUtxowPredFailure[Allegra]](w))
        w match
          case ShelleyUtxowPredFailure.UtxoFailure(u) =>
            // Allegra's UTXO failure is injected into LEDGER under the later builds alone
            u match
              case AllegraUtxoPredFailure.UpdateFailure(p) =>
                Vector(utxow, ("ShelleyPpupPredFailure", inj[ShelleyPpupPredFailure[Allegra]](p)))
              case _ => Vector(utxow)
          case _ => Vector(utxow)
      case ShelleyLedgerPredFailure.DelegsFailure(d) =>
        val delegs = ("ShelleyDelegsPredFailure", inj[ShelleyDelegsPredFailure[Allegra]](d))
        d match
          case ShelleyDelegsPredFailure.DelplFailure(p) =>
            val delpl = ("ShelleyDelplPredFailure", inj[ShelleyDelplPredFailure[Allegra]](p))
            p match
              case ShelleyDelplPredFailure.DelegFailure(g) =>
                Vector(
                  delegs,
                  delpl,
                  ("ShelleyDelegPredFailure", inj[ShelleyDelegPredFailure[Allegra]](g))
                )
              case ShelleyDelplPredFailure.PoolFailure(pl) =>
                Vector(
                  delegs,
                  delpl,
                  ("ShelleyPoolPredFailure", inj[ShelleyPoolPredFailure[Allegra]](pl))
                )
      case other =>
        Vector(("ShelleyLedgerPredFailure", inj[ShelleyLedgerPredFailure[Allegra]](other)))

  protected def ledgerEvidence: xyz.kd5ujc.scarab.ledger.era.rules.LedgerPredFailure[Allegra] =:=
    Rec = summon

  protected def eraLedger(
      globals: Globals,
      start: LS,
      env: LedgerEnv[Allegra],
      tx: Tx[TxLevel.Top, Allegra],
      context: UtxoContext[Allegra],
      verdicts: Verdicts,
      decoder: ScriptDecoder[Id]
  ): Either[Defect, Either[NonEmptyChain[Rec], LS]] =
    val r = ledgerRun
    import RuleT.given
    import r.given
    r.judge(globals, start, RuleT.Policy.Accumulate)(
      ShelleyLedger.ledgerTransition[r.F, Allegra](env, tx, context, verdicts, decoder)
    )

  protected def eraLedgers(
      globals: Globals,
      start: LSS,
      env: LedgersEnv[Allegra],
      txs: Vector[Tx[TxLevel.Top, Allegra]],
      context: UtxoContext[Allegra],
      verdicts: Verdicts,
      decoder: ScriptDecoder[Id],
      policy: RuleT.Policy
  ): Either[Defect, Either[NonEmptyChain[ShelleyLedgersPredFailure[Allegra]], LSS]] =
    val r = ledgersRun
    import RuleT.given
    import r.given
    r.judge(globals, start, policy)(
      ShelleyLedgers.shelleyLedgersTransition[r.F, Allegra](env, txs, context, verdicts, decoder)
    )

/** Shelley's LEDGER and LEDGERS at Mary. */
class MaryEraLedgerSuite
    extends PreAlonzoLedgerSuite[Mary](
      RefusalEra.Mary,
      ProtocolEra.Mary,
      "Mary",
      Map("fixtures/eras" -> (98, 97, 1), "fixtures/chain-dep" -> (96, 95, 1))
    ):
  import PreAlonzoUtxoSuite.{flatAllegraOf, flatPpupOf}

  protected def mempoolEra: xyz.kd5ujc.scarab.ledger.era.rules.LedgerMempoolEra[Mary] =
    xyz.kd5ujc.scarab.ledger.era.rules.LedgerMempoolEra.SMary
  protected def decode(parts: Block.Transaction): Either[EraTxError, Tx[TxLevel.Top, Mary]] =
    MaryTx.decode(parts, StateLayout.Node11_1)
  protected def injectShelley(build: ReferenceBuild): InjectShelleyUtxoFailure[Mary] =
    MaryUtxo.injectShelleyFailure(build)
  protected def projectUtxo(f: UtxoPredFailure[Mary]): UtxoFailure =
    flatAllegraOf[Mary](f)(flatPpupOf[Mary])
  protected def reinjected(f: Rec): Vector[(String, Rec)] =
    def inj[A](x: A)(using i: InjectLedgerFailure[A, Mary]): Rec = i.injectFailure(x)
    f match
      case ShelleyLedgerPredFailure.UtxowFailure(w) =>
        val utxow = ("ShelleyUtxowPredFailure", inj[ShelleyUtxowPredFailure[Mary]](w))
        w match
          case ShelleyUtxowPredFailure.UtxoFailure(u) =>
            // Allegra's UTXO failure is injected into LEDGER under the later builds alone
            u match
              case AllegraUtxoPredFailure.UpdateFailure(p) =>
                Vector(utxow, ("ShelleyPpupPredFailure", inj[ShelleyPpupPredFailure[Mary]](p)))
              case _ => Vector(utxow)
          case _ => Vector(utxow)
      case ShelleyLedgerPredFailure.DelegsFailure(d) =>
        val delegs = ("ShelleyDelegsPredFailure", inj[ShelleyDelegsPredFailure[Mary]](d))
        d match
          case ShelleyDelegsPredFailure.DelplFailure(p) =>
            val delpl = ("ShelleyDelplPredFailure", inj[ShelleyDelplPredFailure[Mary]](p))
            p match
              case ShelleyDelplPredFailure.DelegFailure(g) =>
                Vector(
                  delegs,
                  delpl,
                  ("ShelleyDelegPredFailure", inj[ShelleyDelegPredFailure[Mary]](g))
                )
              case ShelleyDelplPredFailure.PoolFailure(pl) =>
                Vector(
                  delegs,
                  delpl,
                  ("ShelleyPoolPredFailure", inj[ShelleyPoolPredFailure[Mary]](pl))
                )
      case other => Vector(("ShelleyLedgerPredFailure", inj[ShelleyLedgerPredFailure[Mary]](other)))

  protected def ledgerEvidence: xyz.kd5ujc.scarab.ledger.era.rules.LedgerPredFailure[Mary] =:= Rec =
    summon

  protected def eraLedger(
      globals: Globals,
      start: LS,
      env: LedgerEnv[Mary],
      tx: Tx[TxLevel.Top, Mary],
      context: UtxoContext[Mary],
      verdicts: Verdicts,
      decoder: ScriptDecoder[Id]
  ): Either[Defect, Either[NonEmptyChain[Rec], LS]] =
    val r = ledgerRun
    import RuleT.given
    import r.given
    r.judge(globals, start, RuleT.Policy.Accumulate)(
      ShelleyLedger.ledgerTransition[r.F, Mary](env, tx, context, verdicts, decoder)
    )

  protected def eraLedgers(
      globals: Globals,
      start: LSS,
      env: LedgersEnv[Mary],
      txs: Vector[Tx[TxLevel.Top, Mary]],
      context: UtxoContext[Mary],
      verdicts: Verdicts,
      decoder: ScriptDecoder[Id],
      policy: RuleT.Policy
  ): Either[Defect, Either[NonEmptyChain[ShelleyLedgersPredFailure[Mary]], LSS]] =
    val r = ledgersRun
    import RuleT.given
    import r.given
    r.judge(globals, start, policy)(
      ShelleyLedgers.shelleyLedgersTransition[r.F, Mary](env, txs, context, verdicts, decoder)
    )

/** The injections of Shelley's LEDGER and LEDGERS at Shelley, Allegra and Mary (`InjectRuleFailure
  * "LEDGER"`, `Shelley/Rules/Ledger.hs:147-168`, `Allegra/Rules/Ledger.hs:16-37`,
  * `Mary/Rules/Ledger.hs:16-37`; `InjectRuleFailure "LEDGERS"`, `Shelley/Rules/Ledgers.hs:101-125`,
  * `Allegra/Rules/Ledgers.hs:15-39`, `Mary/Rules/Ledgers.hs:15-39`, cardano-ledger f649f975), each
  * instance summoned and compared with the failure the embeddings of UTXOW and DELEGS in LEDGER
  * (`EmbedInShelleyLedger`) and of LEDGER in LEDGERS (`EmbedLedgerInLedgers`) make of it; Shelley's
  * UTXO failures by each build's injection; the later builds' instances (29a7d656 and 9df9f98c):
  * Shelley's `AccountAlreadyRegistered` into LEDGER at the three eras and Allegra's UTXO failure
  * into Allegra's and Mary's LEDGER, under those builds only, and into LEDGERS under none; and the
  * embeddings' events.
  */
class PreAlonzoLedgerInjectionSuite extends munit.FunSuite:
  import xyz.kd5ujc.scarab.ledger.era.rules.*
  import xyz.kd5ujc.scarab.ledger.state.{Coin, StakePool}
  private def right[A](what: String)(e: Either[?, A]): A = e.fold(x => fail(s"$what: $x"), identity)
  private val poolId: KeyHash[StakePool] =
    right("pool")(KeyHash.fromBytes[StakePool](Bytes(Vector.fill(28)(3.toByte))))
  private val credential: Credential[Staking] =
    Credential.KeyHashObj(
      right("key")(KeyHash.fromBytes[Staking](Bytes(Vector.fill(28)(7.toByte))))
    )
  private val later = Vector(ReferenceBuild.Release11_2, ReferenceBuild.Leios)

  /** A failure of each type below the LEDGER of era `E`, and the embeddings that wrap them. */
  private final class Cases[E <: EraTag](
      val embed: EmbedInShelleyLedger[E],
      val ledgers: EmbedLedgerInLedgers[E],
      embedUtxo: EmbedUtxoInUtxow[E],
      embedDelpl: EmbedDelplInDelegs[E],
      inDelplOf: EmbedInDelpl[E]
  )(using
      utxowOf: UtxowPredFailure[E] =:= ShelleyUtxowPredFailure[E],
      poolOf: PoolPredFailure[E] =:= ShelleyPoolPredFailure[E]
  ):
    val shelleyW: ShelleyUtxowPredFailure[E] =
      ShelleyUtxowPredFailure.InvalidWitnessesUTXOW[E](NonEmptyList.one(Bytes.empty))
    val ppup: ShelleyPpupPredFailure[E] =
      ShelleyPpupPredFailure.NonGenesisUpdatePPUP[E](Mismatch(Set.empty, Set.empty))
    val shelleyU: ShelleyUtxoPredFailure[E] = ShelleyUtxoPredFailure.InputSetEmptyUTxO[E]()
    val allegraU: AllegraUtxoPredFailure[E] = AllegraUtxoPredFailure.InputSetEmptyUTxO[E]()
    val deleg: ShelleyDelegPredFailure[E] = ShelleyDelegPredFailure.WrongCertificateTypeDELEG[E]()
    val pool: ShelleyPoolPredFailure[E] =
      ShelleyPoolPredFailure.StakePoolNotRegisteredOnKeyPOOL[E](poolId)
    val delpl: ShelleyDelplPredFailure[E] = inDelplOf.wrapDelegFailed(deleg)
    val delegs: ShelleyDelegsPredFailure[E] = embedDelpl.wrapFailed(delpl)
    val shelleyL: ShelleyLedgerPredFailure[E] =
      ShelleyLedgerPredFailure.ShelleyWithdrawalsMissingAccounts[E](Map.empty)

    def utxow(f: ShelleyUtxowPredFailure[E]): LedgerPredFailure[E] =
      embed.wrapUtxowFailed(utxowOf.flip(f))
    def utxo(f: UtxoPredFailure[E]): LedgerPredFailure[E] =
      embed.wrapUtxowFailed(embedUtxo.wrapFailed(f))
    def delegsW(f: ShelleyDelplPredFailure[E]): LedgerPredFailure[E] =
      embed.wrapDelegsFailed(embedDelpl.wrapFailed(f))
    def inDelpl: EmbedInDelpl[E] = inDelplOf
    def poolW: LedgerPredFailure[E] = delegsW(inDelplOf.wrapPoolFailed(poolOf.flip(pool)))

    /** DELEG's refusal of a registration the later builds inject `AccountAlreadyRegistered` as. */
    def registered: LedgerPredFailure[E] =
      delegsW(
        inDelplOf.wrapDelegFailed(
          ShelleyDelegPredFailure.StakeKeyAlreadyRegisteredDELEG[E](credential)
        )
      )

  private def checkAll[E <: EraTag](
      name: String,
      belowLedger: Vector[
        (String, LedgerPredFailure[E], LedgersPredFailure[E], LedgerPredFailure[E])
      ],
      ledgers: EmbedLedgerInLedgers[E]
  ): Unit =
    assertEquals(belowLedger.size, 7, name)
    belowLedger.foreach { (what, inLedger, inLedgers, wrapped) =>
      assertEquals(inLedger, wrapped, s"$name $what")
      assertEquals(inLedgers, ledgers.wrapFailed(wrapped), s"$name $what")
    }

  private object ShelleyCases:
    val c = Cases[Shelley](
      EmbedInShelleyLedger.shelley,
      EmbedLedgerInLedgers.shelley,
      EmbedUtxoInUtxow.shelley,
      EmbedDelplInDelegs.shelley,
      EmbedInDelpl.shelley
    )
    import c.*
    val belowLedger: Vector[
      (String, LedgerPredFailure[Shelley], LedgersPredFailure[Shelley], LedgerPredFailure[Shelley])
    ] =
      Vector(
        (
          "ShelleyUtxowPredFailure",
          summon[InjectLedgerFailure[ShelleyUtxowPredFailure[Shelley], Shelley]]
            .injectFailure(shelleyW),
          summon[InjectLedgersFailure[ShelleyUtxowPredFailure[Shelley], Shelley]]
            .injectFailure(shelleyW),
          utxow(shelleyW)
        ),
        (
          "ShelleyUtxoPredFailure",
          summon[InjectLedgerFailure[ShelleyUtxoPredFailure[Shelley], Shelley]]
            .injectFailure(shelleyU),
          summon[InjectLedgersFailure[ShelleyUtxoPredFailure[Shelley], Shelley]]
            .injectFailure(shelleyU),
          utxo(shelleyU)
        ),
        (
          "ShelleyPpupPredFailure",
          summon[InjectLedgerFailure[ShelleyPpupPredFailure[Shelley], Shelley]].injectFailure(ppup),
          summon[InjectLedgersFailure[ShelleyPpupPredFailure[Shelley], Shelley]]
            .injectFailure(ppup),
          utxo(ShelleyUtxoPredFailure.UpdateFailure(ppup))
        ),
        (
          "ShelleyDelegsPredFailure",
          summon[InjectLedgerFailure[ShelleyDelegsPredFailure[Shelley], Shelley]]
            .injectFailure(delegs),
          summon[InjectLedgersFailure[ShelleyDelegsPredFailure[Shelley], Shelley]]
            .injectFailure(delegs),
          embed.wrapDelegsFailed(delegs)
        ),
        (
          "ShelleyDelplPredFailure",
          summon[InjectLedgerFailure[ShelleyDelplPredFailure[Shelley], Shelley]]
            .injectFailure(delpl),
          summon[InjectLedgersFailure[ShelleyDelplPredFailure[Shelley], Shelley]]
            .injectFailure(delpl),
          delegsW(delpl)
        ),
        (
          "ShelleyPoolPredFailure",
          summon[InjectLedgerFailure[ShelleyPoolPredFailure[Shelley], Shelley]].injectFailure(pool),
          summon[InjectLedgersFailure[ShelleyPoolPredFailure[Shelley], Shelley]]
            .injectFailure(pool),
          poolW
        ),
        (
          "ShelleyDelegPredFailure",
          summon[InjectLedgerFailure[ShelleyDelegPredFailure[Shelley], Shelley]]
            .injectFailure(deleg),
          summon[InjectLedgersFailure[ShelleyDelegPredFailure[Shelley], Shelley]]
            .injectFailure(deleg),
          delegsW(inDelpl.wrapDelegFailed(deleg))
        )
      )

  private object AllegraCases:
    val c = Cases[Allegra](
      EmbedInShelleyLedger.allegra,
      EmbedLedgerInLedgers.allegra,
      EmbedUtxoInUtxow.allegra,
      EmbedDelplInDelegs.allegra,
      EmbedInDelpl.allegra
    )
    import c.*
    val belowLedger: Vector[
      (String, LedgerPredFailure[Allegra], LedgersPredFailure[Allegra], LedgerPredFailure[Allegra])
    ] =
      Vector(
        (
          "ShelleyUtxowPredFailure",
          summon[InjectLedgerFailure[ShelleyUtxowPredFailure[Allegra], Allegra]]
            .injectFailure(shelleyW),
          summon[InjectLedgersFailure[ShelleyUtxowPredFailure[Allegra], Allegra]]
            .injectFailure(shelleyW),
          utxow(shelleyW)
        ),
        (
          "ShelleyPpupPredFailure",
          summon[InjectLedgerFailure[ShelleyPpupPredFailure[Allegra], Allegra]].injectFailure(ppup),
          summon[InjectLedgersFailure[ShelleyPpupPredFailure[Allegra], Allegra]]
            .injectFailure(ppup),
          utxo(AllegraUtxoPredFailure.UpdateFailure(ppup))
        ),
        (
          "ShelleyDelegsPredFailure",
          summon[InjectLedgerFailure[ShelleyDelegsPredFailure[Allegra], Allegra]]
            .injectFailure(delegs),
          summon[InjectLedgersFailure[ShelleyDelegsPredFailure[Allegra], Allegra]]
            .injectFailure(delegs),
          embed.wrapDelegsFailed(delegs)
        ),
        (
          "ShelleyDelplPredFailure",
          summon[InjectLedgerFailure[ShelleyDelplPredFailure[Allegra], Allegra]]
            .injectFailure(delpl),
          summon[InjectLedgersFailure[ShelleyDelplPredFailure[Allegra], Allegra]]
            .injectFailure(delpl),
          delegsW(delpl)
        ),
        (
          "ShelleyPoolPredFailure",
          summon[InjectLedgerFailure[ShelleyPoolPredFailure[Allegra], Allegra]].injectFailure(pool),
          summon[InjectLedgersFailure[ShelleyPoolPredFailure[Allegra], Allegra]]
            .injectFailure(pool),
          poolW
        ),
        (
          "ShelleyDelegPredFailure",
          summon[InjectLedgerFailure[ShelleyDelegPredFailure[Allegra], Allegra]]
            .injectFailure(deleg),
          summon[InjectLedgersFailure[ShelleyDelegPredFailure[Allegra], Allegra]]
            .injectFailure(deleg),
          delegsW(inDelpl.wrapDelegFailed(deleg))
        ),
        (
          "ShelleyLedgerPredFailure",
          summon[InjectLedgerFailure[ShelleyLedgerPredFailure[Allegra], Allegra]]
            .injectFailure(shelleyL),
          summon[InjectLedgersFailure[ShelleyLedgerPredFailure[Allegra], Allegra]]
            .injectFailure(shelleyL),
          shelleyL
        )
      )

  private object MaryCases:
    val c = Cases[Mary](
      EmbedInShelleyLedger.mary,
      EmbedLedgerInLedgers.mary,
      EmbedUtxoInUtxow.mary,
      EmbedDelplInDelegs.mary,
      EmbedInDelpl.mary
    )
    import c.*
    val belowLedger: Vector[
      (String, LedgerPredFailure[Mary], LedgersPredFailure[Mary], LedgerPredFailure[Mary])
    ] =
      Vector(
        (
          "ShelleyUtxowPredFailure",
          summon[InjectLedgerFailure[ShelleyUtxowPredFailure[Mary], Mary]].injectFailure(shelleyW),
          summon[InjectLedgersFailure[ShelleyUtxowPredFailure[Mary], Mary]].injectFailure(shelleyW),
          utxow(shelleyW)
        ),
        (
          "ShelleyPpupPredFailure",
          summon[InjectLedgerFailure[ShelleyPpupPredFailure[Mary], Mary]].injectFailure(ppup),
          summon[InjectLedgersFailure[ShelleyPpupPredFailure[Mary], Mary]].injectFailure(ppup),
          utxo(AllegraUtxoPredFailure.UpdateFailure(ppup))
        ),
        (
          "ShelleyDelegsPredFailure",
          summon[InjectLedgerFailure[ShelleyDelegsPredFailure[Mary], Mary]].injectFailure(delegs),
          summon[InjectLedgersFailure[ShelleyDelegsPredFailure[Mary], Mary]].injectFailure(delegs),
          embed.wrapDelegsFailed(delegs)
        ),
        (
          "ShelleyDelplPredFailure",
          summon[InjectLedgerFailure[ShelleyDelplPredFailure[Mary], Mary]].injectFailure(delpl),
          summon[InjectLedgersFailure[ShelleyDelplPredFailure[Mary], Mary]].injectFailure(delpl),
          delegsW(delpl)
        ),
        (
          "ShelleyPoolPredFailure",
          summon[InjectLedgerFailure[ShelleyPoolPredFailure[Mary], Mary]].injectFailure(pool),
          summon[InjectLedgersFailure[ShelleyPoolPredFailure[Mary], Mary]].injectFailure(pool),
          poolW
        ),
        (
          "ShelleyDelegPredFailure",
          summon[InjectLedgerFailure[ShelleyDelegPredFailure[Mary], Mary]].injectFailure(deleg),
          summon[InjectLedgersFailure[ShelleyDelegPredFailure[Mary], Mary]].injectFailure(deleg),
          delegsW(inDelpl.wrapDelegFailed(deleg))
        ),
        (
          "ShelleyLedgerPredFailure",
          summon[InjectLedgerFailure[ShelleyLedgerPredFailure[Mary], Mary]].injectFailure(shelleyL),
          summon[InjectLedgersFailure[ShelleyLedgerPredFailure[Mary], Mary]]
            .injectFailure(shelleyL),
          shelleyL
        )
      )

  test("Shelley: each injection into LEDGER and LEDGERS is the embeddings' wrapping") {
    import ShelleyCases.*
    import c.*
    checkAll[Shelley]("Shelley", belowLedger, ledgers)
    assertEquals(
      summon[InjectLedgerFailure[ShelleyLedgerPredFailure[Shelley], Shelley]]
        .injectFailure(shelleyL),
      shelleyL
    )
    assertEquals(
      summon[InjectLedgersFailure[ShelleyLedgerPredFailure[Shelley], Shelley]]
        .injectFailure(shelleyL),
      ledgers.wrapFailed(shelleyL)
    )
    val wrapped = ledgers.wrapFailed(shelleyL)
    assertEquals(
      summon[InjectLedgersFailure[ShelleyLedgersPredFailure[Shelley], Shelley]]
        .injectFailure(wrapped),
      wrapped
    )
    // Shelley's UTXO is Shelley's own, its failure the same under every build
    // (`InjectUtxoFailure.shelley`): no instance is a function of the build
  }

  test("Allegra: each injection into LEDGER and LEDGERS is the embeddings' wrapping") {
    import AllegraCases.*
    import c.*
    checkAll[Allegra]("Allegra", belowLedger, ledgers)
    val wrapped = ledgers.wrapFailed(shelleyL)
    assertEquals(
      summon[InjectLedgersFailure[ShelleyLedgersPredFailure[Allegra], Allegra]]
        .injectFailure(wrapped),
      wrapped
    )
    ReferenceBuild.values.foreach { build =>
      val inUtxo = AllegraUtxo.injectShelleyFailure(build)
      val inLedger = InjectLedgerFailure.allegraShelleyUtxo(inUtxo).injectFailure(shelleyU)
      assertEquals(inLedger, utxo(inUtxo.injectFailure(shelleyU)), build.name)
      assertEquals(
        InjectLedgersFailure.allegraShelleyUtxo(inUtxo).injectFailure(shelleyU),
        ledgers.wrapFailed(inLedger),
        build.name
      )
    }
  }

  test("Mary: each injection into LEDGER and LEDGERS is the embeddings' wrapping") {
    import MaryCases.*
    import c.*
    checkAll[Mary]("Mary", belowLedger, ledgers)
    val wrapped = ledgers.wrapFailed(shelleyL)
    assertEquals(
      summon[InjectLedgersFailure[ShelleyLedgersPredFailure[Mary], Mary]].injectFailure(wrapped),
      wrapped
    )
    ReferenceBuild.values.foreach { build =>
      val inUtxo = MaryUtxo.injectShelleyFailure(build)
      val inLedger = InjectLedgerFailure.maryShelleyUtxo(inUtxo).injectFailure(shelleyU)
      assertEquals(inLedger, utxo(inUtxo.injectFailure(shelleyU)), build.name)
      assertEquals(
        InjectLedgersFailure.maryShelleyUtxo(inUtxo).injectFailure(shelleyU),
        ledgers.wrapFailed(inLedger),
        build.name
      )
    }
  }

  /** A per-build injection `of`: none under 11.1, `expected` under the later builds. */
  private def perBuild[F, E <: EraTag](
      name: String,
      of: ReferenceBuild => Option[InjectLedgerFailure[F, E]],
      failure: F,
      expected: LedgerPredFailure[E]
  ): Unit =
    ReferenceBuild.values.foreach { build =>
      val injected = of(build).map(_.injectFailure(failure))
      build match
        case ReferenceBuild.Release11_1 => assertEquals(injected, None, s"$name ${build.name}")
        case ReferenceBuild.Release11_2 | ReferenceBuild.Leios =>
          assertEquals(injected, Some(expected), s"$name ${build.name}")
    }

  test(
    "Shelley: AccountAlreadyRegistered goes into LEDGER under the later builds, into LEDGERS under none"
  ) {
    import ShelleyCases.c.*
    // `Shelley/Rules/Ledger.hs:152-153` (cardano-ledger 29a7d656 and 9df9f98c); f649f975 has none
    perBuild(
      "Shelley",
      InjectLedgerFailure.shelleyAccountAlreadyRegistered,
      AccountAlreadyRegistered[Shelley](credential),
      registered
    )
    // a control: the names resolve here, so the absences below are of the instances alone
    assert(
      scala.compiletime.testing.typeChecks(
        "summon[InjectLedgerFailure[ShelleyLedgerPredFailure[Shelley], Shelley]]"
      )
    )
    assert(
      !scala.compiletime.testing.typeChecks(
        "summon[InjectLedgerFailure[AccountAlreadyRegistered[Shelley], Shelley]]"
      )
    )
    later.foreach { build =>
      given InjectLedgerFailure[AccountAlreadyRegistered[Shelley], Shelley] = InjectLedgerFailure
        .shelleyAccountAlreadyRegistered(build)
        .getOrElse(fail(s"no injection under ${build.name}"))
      assertEquals(
        summon[InjectLedgerFailure[AccountAlreadyRegistered[Shelley], Shelley]]
          .injectFailure(AccountAlreadyRegistered[Shelley](credential)),
        registered,
        build.name
      )
      assert(
        !scala.compiletime.testing.typeChecks(
          "summon[InjectLedgersFailure[AccountAlreadyRegistered[Shelley], Shelley]]"
        ),
        build.name
      )
    }
  }

  test(
    "Allegra: AccountAlreadyRegistered and Allegra's UTXO failure go into LEDGER under the later builds, into LEDGERS under none"
  ) {
    import AllegraCases.c.*
    // `Allegra/Rules/Ledger.hs:17-18` and `:28-29` (cardano-ledger 29a7d656 and 9df9f98c);
    // f649f975 has neither
    perBuild(
      "Allegra AccountAlreadyRegistered",
      InjectLedgerFailure.allegraAccountAlreadyRegistered,
      AccountAlreadyRegistered[Allegra](credential),
      registered
    )
    perBuild(
      "Allegra AllegraUtxoPredFailure",
      InjectLedgerFailure.allegraAllegraUtxo,
      allegraU,
      utxo(allegraU)
    )
    // a control: the names resolve here, so the absences below are of the instances alone
    assert(
      scala.compiletime.testing.typeChecks(
        "summon[InjectLedgerFailure[ShelleyLedgerPredFailure[Allegra], Allegra]]"
      )
    )
    assert(
      !scala.compiletime.testing.typeChecks(
        "summon[InjectLedgerFailure[AccountAlreadyRegistered[Allegra], Allegra]]"
      )
    )
    assert(
      !scala.compiletime.testing.typeChecks(
        "summon[InjectLedgerFailure[AllegraUtxoPredFailure[Allegra], Allegra]]"
      )
    )
    later.foreach { build =>
      given InjectLedgerFailure[AccountAlreadyRegistered[Allegra], Allegra] = InjectLedgerFailure
        .allegraAccountAlreadyRegistered(build)
        .getOrElse(fail(s"no injection under ${build.name}"))
      given InjectLedgerFailure[AllegraUtxoPredFailure[Allegra], Allegra] = InjectLedgerFailure
        .allegraAllegraUtxo(build)
        .getOrElse(fail(s"no injection under ${build.name}"))
      assertEquals(
        summon[InjectLedgerFailure[AccountAlreadyRegistered[Allegra], Allegra]]
          .injectFailure(AccountAlreadyRegistered[Allegra](credential)),
        registered,
        build.name
      )
      assertEquals(
        summon[InjectLedgerFailure[AllegraUtxoPredFailure[Allegra], Allegra]]
          .injectFailure(allegraU),
        utxo(allegraU),
        build.name
      )
      assert(
        !scala.compiletime.testing.typeChecks(
          "summon[InjectLedgersFailure[AccountAlreadyRegistered[Allegra], Allegra]]"
        ),
        build.name
      )
      assert(
        !scala.compiletime.testing.typeChecks(
          "summon[InjectLedgersFailure[AllegraUtxoPredFailure[Allegra], Allegra]]"
        ),
        build.name
      )
    }
  }

  test(
    "Mary: AccountAlreadyRegistered and Allegra's UTXO failure go into LEDGER under the later builds, into LEDGERS under none"
  ) {
    import MaryCases.c.*
    // `Mary/Rules/Ledger.hs:22-23` and `:28-29` (cardano-ledger 29a7d656 and 9df9f98c); f649f975
    // has neither
    perBuild(
      "Mary AccountAlreadyRegistered",
      InjectLedgerFailure.maryAccountAlreadyRegistered,
      AccountAlreadyRegistered[Mary](credential),
      registered
    )
    perBuild(
      "Mary AllegraUtxoPredFailure",
      InjectLedgerFailure.maryAllegraUtxo,
      allegraU,
      utxo(allegraU)
    )
    // a control: the names resolve here, so the absences below are of the instances alone
    assert(
      scala.compiletime.testing.typeChecks(
        "summon[InjectLedgerFailure[ShelleyLedgerPredFailure[Mary], Mary]]"
      )
    )
    assert(
      !scala.compiletime.testing.typeChecks(
        "summon[InjectLedgerFailure[AccountAlreadyRegistered[Mary], Mary]]"
      )
    )
    assert(
      !scala.compiletime.testing.typeChecks(
        "summon[InjectLedgerFailure[AllegraUtxoPredFailure[Mary], Mary]]"
      )
    )
    later.foreach { build =>
      given InjectLedgerFailure[AccountAlreadyRegistered[Mary], Mary] = InjectLedgerFailure
        .maryAccountAlreadyRegistered(build)
        .getOrElse(fail(s"no injection under ${build.name}"))
      given InjectLedgerFailure[AllegraUtxoPredFailure[Mary], Mary] = InjectLedgerFailure
        .maryAllegraUtxo(build)
        .getOrElse(fail(s"no injection under ${build.name}"))
      assertEquals(
        summon[InjectLedgerFailure[AccountAlreadyRegistered[Mary], Mary]]
          .injectFailure(AccountAlreadyRegistered[Mary](credential)),
        registered,
        build.name
      )
      assertEquals(
        summon[InjectLedgerFailure[AllegraUtxoPredFailure[Mary], Mary]].injectFailure(allegraU),
        utxo(allegraU),
        build.name
      )
      assert(
        !scala.compiletime.testing.typeChecks(
          "summon[InjectLedgersFailure[AccountAlreadyRegistered[Mary], Mary]]"
        ),
        build.name
      )
      assert(
        !scala.compiletime.testing.typeChecks(
          "summon[InjectLedgersFailure[AllegraUtxoPredFailure[Mary], Mary]]"
        ),
        build.name
      )
    }
  }

  test("Shelley, Allegra, Mary: LEDGER's embeddings, and LEDGER's in LEDGERS, wrap their events") {
    val shelleyW = ShelleyUtxowEvent.UtxoEvent[Shelley](
      ShelleyUtxoEvent.TotalDeposits(Bytes.empty, Coin.zero)
    )
    val shelleyD = ShelleyDelegsEvent.DelplEvent[Shelley](
      ShelleyDelplEvent.DelegEvent(ShelleyDelegEvent.DelegNewEpoch(EpochNo.fromUnsigned(1L)))
    )
    assertEquals(
      EmbedLedgerInLedgers.shelley.wrapEvent(EmbedInShelleyLedger.shelley.wrapUtxowEvent(shelleyW)),
      ShelleyLedgersEvent.LedgerEvent[Shelley](ShelleyLedgerEvent.UtxowEvent(shelleyW))
    )
    assertEquals(
      EmbedLedgerInLedgers.shelley.wrapEvent(
        EmbedInShelleyLedger.shelley.wrapDelegsEvent(shelleyD)
      ),
      ShelleyLedgersEvent.LedgerEvent[Shelley](ShelleyLedgerEvent.DelegsEvent(shelleyD))
    )
    val allegraW = ShelleyUtxowEvent.UtxoEvent[Allegra](
      AllegraUtxoEvent.TotalDeposits(Bytes.empty, Coin.zero)
    )
    val allegraD = ShelleyDelegsEvent.DelplEvent[Allegra](
      ShelleyDelplEvent.DelegEvent(ShelleyDelegEvent.DelegNewEpoch(EpochNo.fromUnsigned(1L)))
    )
    assertEquals(
      EmbedLedgerInLedgers.allegra.wrapEvent(EmbedInShelleyLedger.allegra.wrapUtxowEvent(allegraW)),
      ShelleyLedgersEvent.LedgerEvent[Allegra](ShelleyLedgerEvent.UtxowEvent(allegraW))
    )
    assertEquals(
      EmbedLedgerInLedgers.allegra.wrapEvent(
        EmbedInShelleyLedger.allegra.wrapDelegsEvent(allegraD)
      ),
      ShelleyLedgersEvent.LedgerEvent[Allegra](ShelleyLedgerEvent.DelegsEvent(allegraD))
    )
    val maryW = ShelleyUtxowEvent.UtxoEvent[Mary](
      AllegraUtxoEvent.TotalDeposits(Bytes.empty, Coin.zero)
    )
    val maryD = ShelleyDelegsEvent.DelplEvent[Mary](
      ShelleyDelplEvent.DelegEvent(ShelleyDelegEvent.DelegNewEpoch(EpochNo.fromUnsigned(1L)))
    )
    assertEquals(
      EmbedLedgerInLedgers.mary.wrapEvent(EmbedInShelleyLedger.mary.wrapUtxowEvent(maryW)),
      ShelleyLedgersEvent.LedgerEvent[Mary](ShelleyLedgerEvent.UtxowEvent(maryW))
    )
    assertEquals(
      EmbedLedgerInLedgers.mary.wrapEvent(EmbedInShelleyLedger.mary.wrapDelegsEvent(maryD)),
      ShelleyLedgersEvent.LedgerEvent[Mary](ShelleyLedgerEvent.DelegsEvent(maryD))
    )
  }

  /** Shelley's LEDGER takes the evidence that the era's annotated transaction is the transaction
    * (`type StAnnTx l era = Tx l era`, `Shelley/Tx.hs:204`, `Allegra/Tx.hs:60`, `Mary/Tx.hs:51`,
    * cardano-ledger f649f975), which Alonzo's and Babbage's, annotated by `mkAlonzoStAnnTx`, do not
    * have: their LEDGER is Alonzo's, as `EraRule "LEDGER" era ~ LEDGER era`
    * (`Shelley/Rules/Ledger.hs:313`, cardano-ledger f649f975) selects it in the reference.
    */
  test(
    "Shelley's LEDGER: its evidence holds at Shelley, Allegra and Mary, not at Alonzo or Babbage"
  ) {
    val _ = (
      summon[Tx[TxLevel.Top, Shelley] =:= StAnnTx[TxLevel.Top, Shelley]],
      summon[Tx[TxLevel.Top, Allegra] =:= StAnnTx[TxLevel.Top, Allegra]],
      summon[Tx[TxLevel.Top, Mary] =:= StAnnTx[TxLevel.Top, Mary]]
    )
    assert(
      !scala.compiletime.testing.typeChecks(
        "summon[Tx[TxLevel.Top, xyz.kd5ujc.scarab.ledger.state.Alonzo] =:= StAnnTx[TxLevel.Top, xyz.kd5ujc.scarab.ledger.state.Alonzo]]"
      )
    )
    assert(
      !scala.compiletime.testing.typeChecks(
        "summon[Tx[TxLevel.Top, xyz.kd5ujc.scarab.ledger.state.Babbage] =:= StAnnTx[TxLevel.Top, xyz.kd5ujc.scarab.ledger.state.Babbage]]"
      )
    )
    // controls: the same expression at Mary, and the eras' names, resolve
    assert(
      scala.compiletime.testing.typeChecks(
        "summon[Tx[TxLevel.Top, xyz.kd5ujc.scarab.ledger.state.Mary] =:= StAnnTx[TxLevel.Top, xyz.kd5ujc.scarab.ledger.state.Mary]]"
      )
    )
    assert(
      scala.compiletime.testing.typeChecks(
        "summon[(xyz.kd5ujc.scarab.ledger.state.Alonzo, xyz.kd5ujc.scarab.ledger.state.Babbage) <:< (EraTag, EraTag)]"
      )
    )
  }
