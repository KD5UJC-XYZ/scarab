// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.rules

import cats.{Functor, Id, Monad}
import cats.data.{Chain, NonEmptyList, NonEmptyMap}
import cats.mtl.{Ask, Raise, Stateful, Tell}
import cats.syntax.all.*
import scala.collection.immutable.SortedMap
import xyz.kd5ujc.scarab.ledger.{
  GovActionState as StoredGovActionState,
  PosixClock,
  TranslationError,
  LedgerDefect,
  LedgerFailure,
  Proposals as StoredProposals,
  Verdicts
}
import xyz.kd5ujc.scarab.plutus.{ScriptDecoder, ScriptEvaluator}
import xyz.kd5ujc.scarab.ledger.era.*
import xyz.kd5ujc.scarab.ledger.era.Relation.RelEQ
import xyz.kd5ujc.scarab.ledger.era.conway.{ConwayProposals, ConwayTxCert, ConwayUTxO}
import xyz.kd5ujc.scarab.ledger.rules.{Globals, Judge, Sts, Test, focus}
import xyz.kd5ujc.scarab.ledger.state.{
  AccountAddress,
  AccountId,
  Alonzo,
  Babbage,
  CertState,
  ChainAccountState,
  Coin,
  Conway,
  ConwayGovState,
  Credential,
  EpochNo,
  EraTag,
  GovState,
  Hash32,
  KeyHash,
  LedgerState,
  ScriptHash,
  SlotNo,
  TxIx,
  UTxOState,
  VocabError,
  Withdrawals
}

// Conway's LEDGER and the LEDGERS it runs in, as the reference writes them (cardano-ledger
// f649f975 `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ledger.hs`, Shelley's
// `Rules/Ledger.hs` for the withdrawals' test and `Rules/Ledgers.hs`, which Conway's LEDGERS is),
// each generic in its era over the reference's classes, the sub-rules run as UTXOW runs UTXO, their
// failures and events embedded ([[EmbedInLedger]]).

private def vocabDefect[F[_]: Monad, A](result: Either[VocabError, A])(using
    Raise[F, LedgerDefect]
): F[A] = Sts.lift[F, LedgerDefect, A](result.leftMap(LedgerFailure.Vocab(_)))

/** The events of a sub-rule, which `wrap` puts in the rule's (`wrapEvent`). */
private def toldIn[F[_], G, H](events: Tell[F, Chain[H]])(wrap: G => H): Tell[F, Chain[G]] =
  new Tell[F, Chain[G]]:
    val functor: Functor[F] = events.functor
    def tell(l: Chain[G]): F[Unit] = events.tell(l.map(wrap))

/** `data LedgerEnv era` (`Shelley/Rules/Ledger.hs:97-104`, cardano-ledger f649f975): the slot, the
  * epoch if known, the transaction's index in its block, the parameters and the chain's accounts.
  */
final case class LedgerEnv[E <: EraTag](
    ledgerSlotNo: BigInt,
    ledgerEpochNo: Option[EpochNo],
    ledgerIx: TxIx,
    ledgerPp: PParams[E],
    ledgerAccount: ChainAccountState
)

/** `data ShelleyLedgersEnv era` (`Shelley/Rules/Ledgers.hs:65-70`, cardano-ledger f649f975). */
final case class LedgersEnv[E <: EraTag](
    ledgersSlotNo: BigInt,
    ledgersEpochNo: EpochNo,
    ledgersPp: PParams[E],
    ledgersAccount: ChainAccountState
)

/** How era `E` reads the node's flat record of the proposals into its [[Proposals]] and writes them
  * back, until the governance state holds the reference's `Proposals era` itself (#85): glue, the
  * reference's `proposalsGovStateL`, Conway's only; Dijkstra's governance state is the era's
  * record, whose proposals its LEDGER is given (`DijkstraLedger`). Only this package makes one.
  */
sealed trait ProposalsRecord[E <: EraTag]:
  def read(stored: StoredProposals): Either[ProposalsReadError, Proposals[E]]
  def write(proposals: Proposals[E]): StoredProposals

  /** An action's state as the node records it, as the rules below LEDGER read the committee's
    * actions ([[CertsEnv]]).
    */
  def storedAction(gas: GovActionState[E]): StoredGovActionState

object ProposalsRecord:
  given conway: ProposalsRecord[Conway] with
    def read(stored: StoredProposals): Either[ProposalsReadError, Proposals[Conway]] =
      ConwayProposals.fromStored(stored)
    def write(proposals: Proposals[Conway]): StoredProposals =
      ConwayProposals.toStored(proposals)
    def storedAction(gas: GovActionState[Conway]): StoredGovActionState =
      ConwayProposals.storedAction(gas)

  /** The proposals of the ledger state's governance record, read into the era's on every `get` and
    * written back on every `set`: a record the era cannot read is raised (`readError`). For a
    * judgment of one transaction, whose LEDGER reads them for CERTS's committee actions and for
    * GOV; a run over many holds them once beside the ledger state instead ([[ConwayBlockRun]]).
    */
  def stateful[F[_]: Monad, E <: EraTag](using
      state: Stateful[F, LedgerState[E]],
      gs: GovState[E] =:= ConwayGovState,
      record: ProposalsRecord[E],
      readError: Raise[F, ProposalsReadError]
  ): Stateful[F, Proposals[E]] = new Stateful[F, Proposals[E]]:
    val monad: Monad[F] = Monad[F]
    def get: F[Proposals[E]] = state.get.flatMap(ls =>
      record
        .read(gs(ls.utxo.gov).proposals)
        .fold(readError.raise[ProposalsReadError, Proposals[E]], Monad[F].pure)
    )
    def set(ps: Proposals[E]): F[Unit] =
      state.modify(
        LedgerState
          .utxo[E]
          .andThen(UTxOState.gov[E])
          .modify(g => gs.flip(gs(g).copy(proposals = record.write(ps))))
      )

/** Shelley's LEDGER (`Shelley/Rules/Ledger.hs`, cardano-ledger f649f975): its transition, the
  * LEDGER of Shelley, Allegra and Mary, and the withdrawals' test, which Alonzo's, Babbage's and
  * Conway's run too.
  */
object ShelleyLedger:
  /** `testIncompleteAndMissingWithdrawals` (`Shelley/Rules/Ledger.hs:341-359`, cardano-ledger
    * f649f975): the withdrawals of an account that is not registered or is on another network, then
    * those that do not take the account's whole balance.
    */
  def testIncompleteAndMissingWithdrawals[F[_]: Monad, E <: EraTag](
      accounts: xyz.kd5ujc.scarab.ledger.state.Accounts[E],
      withdrawals: Withdrawals
  )(using
      a: EraAccounts[E],
      inject: InjectLedgerFailure[ShelleyLedgerPredFailure[E], E],
      ask: Ask[F, Globals],
      judge: Judge[F, LedgerPredFailure[E]]
  ): F[Unit] =
    for
      network <- ask.ask[Globals].map(_.networkId.wire)
      (missingWithdrawals, incompleteWithdrawals) = EraAccounts
        .withdrawalsThatDoNotDrainAccounts[E](withdrawals, network, accounts)
        .fold((Map.empty[AccountAddress, Coin], Map.empty[AccountAddress, Mismatch[RelEQ, Coin]]))(
          (missing, incomplete) => (missing.unWithdrawals, incomplete)
        )
      _ <-
        if missingWithdrawals.isEmpty then Monad[F].unit
        else
          judge.fail(
            inject.injectFailure(
              ShelleyLedgerPredFailure.ShelleyWithdrawalsMissingAccounts(missingWithdrawals)
            )
          )
      _ <- NonEmptyMap
        .fromMap(SortedMap.from(incompleteWithdrawals))
        .traverse_(ms =>
          judge.fail(
            inject.injectFailure(ShelleyLedgerPredFailure.ShelleyIncompleteWithdrawals(ms))
          )
        )
    yield ()

  /** `ledgerTransition` (`Shelley/Rules/Ledger.hs:300-339`, cardano-ledger f649f975; `:315-354` at
    * 9df9f98c), the LEDGER of Shelley, Allegra and Mary (`Shelley/Era.hs:201`, `Allegra/Era.hs:55`,
    * `Mary/Era.hs:45`), generic in its era over the reference's classes. The withdrawals' test on
    * the accounts of the certificate state before the transaction
    * (`testIncompleteAndMissingWithdrawals`, `:323`), then DELEGS on the certificates (`:324-330`),
    * from that state with the withdrawn accounts drained (`drainAccounts`), as a sub-rule, its
    * failures and events embedded ([[EmbedInShelleyLedger]]); then the era's UTXOW (`trans @(EraRule
    * "UTXOW" era)`, `:332-338`, [[UtxowRule]]) with the certificate state before the transaction in
    * its environment, neither drained nor changed by DELEGS, as its refunds and the genesis
    * delegates of its MIR quorum come from it. Every sub-rule runs whatever was recorded before it.
    * These eras have no phase 2, so every transaction runs all three, where Alonzo's LEDGER runs
    * the first two only for a transaction whose scripts pass ([[AlonzoLedger.ledgerTransition]]).
    *
    * The epoch is the environment's, or the slot's by the geometry of `Globals`, as Conway's
    * ([[ConwayLedger.conwayLedgerTransition]]). DELEGS's slot is the environment's as a `SlotNo`,
    * the reference's `Word64`; one outside it is raised as the node's defect, before any rule runs.
    * The withdrawals' test is a predicate (`failOnNonEmptyMap`), evaluated only when the judgment
    * checks predicates (`Extended.hs:703-709`, cardano-ledger f649f975, [[Sts.validating]]); the
    * drain is not.
    *
    * The annotated transaction is the transaction itself (`annotated`, `type StAnnTx l era = Tx l
    * era` at the three eras, `Shelley/Tx.hs:204-206`), which no era from Alonzo has: the reference
    * selects this transition by `EraRule "LEDGER" era ~ LEDGER era` (`:313`), and Alonzo's and
    * Babbage's LEDGER is Alonzo's ([[AlonzoLedger.ledgerTransition]]), so neither can be judged
    * here.
    */
  def ledgerTransition[F[_]: Monad, E <: EraTag](
      env: LedgerEnv[E],
      stAnnTx: StAnnTx[TxLevel.Top, E],
      context: UtxoContext[E],
      verdicts: Verdicts,
      decoder: ScriptDecoder[Id]
  )(using
      t: EraTx[E],
      annotated: Tx[TxLevel.Top, E] =:= StAnnTx[TxLevel.Top, E],
      c: EraCertState[E],
      a: ShelleyEraAccounts[E],
      p: EraPParams[E],
      rep: IsShelleyTxCert[E],
      tc: ShelleyEraTxCertToBabbage[E],
      embedDelpl: EmbedDelplInDelegs[E],
      embedInDelpl: EmbedInDelpl[E],
      pool: InjectPool[E],
      utxow: UtxowRule[F, E],
      injectShelley: InjectLedgerFailure[ShelleyLedgerPredFailure[E], E],
      embed: EmbedInShelleyLedger[E],
      ask: Ask[F, Globals],
      state: Stateful[F, LedgerState[E]],
      judge: Judge[F, LedgerPredFailure[E]],
      events: Tell[F, Chain[LedgerEvent[E]]],
      defect: Raise[F, LedgerDefect]
  ): F[Unit] =
    val top = t.bodyOf.top
    val tx = annotated.flip(stAnnTx)
    val txBody = t.body[TxLevel.Top](tx)(using top)
    val pp = env.ledgerPp
    val certL = LedgerState.cert[E]
    val utxoL = LedgerState.utxo[E]
    val accountsL = c.certDStateL.andThen(
      xyz.kd5ujc.scarab.ledger.state.DState.accounts[
        xyz.kd5ujc.scarab.ledger.state.Accounts[E]
      ]
    )
    val withdrawals = t.bodyOf.withdrawals[TxLevel.Top](txBody)(using top)
    for
      globals <- ask.ask[Globals]
      slot <- vocabDefect[F, SlotNo](SlotNo.fromBigInt(env.ledgerSlotNo))
      curEpochNo <- env.ledgerEpochNo.fold(
        vocabDefect[F, EpochNo](EpochNo.fromBigInt(globals.epochOf(env.ledgerSlotNo)))
      )(Monad[F].pure)
      before <- state.get
      certState = before.cert
      _ <- Sts.validating[F, LedgerPredFailure[E]](
        testIncompleteAndMissingWithdrawals[F, E](accountsL.get(certState), withdrawals)(using
          Monad[F],
          a,
          injectShelley,
          ask,
          judge
        )
      )
      _ <- state.modify(
        certL.replace(accountsL.modify(EraAccounts.drainAccounts[E](withdrawals, _))(certState))
      )
      _ <- judge.nest(
        DELEGS.delegsTransition[E, F](
          DelegsEnv[E](slot, curEpochNo, env.ledgerIx, pp, tx, env.ledgerAccount),
          t.bodyOf.certs[TxLevel.Top](txBody)(using top)
        )(using
          Monad[F],
          rep,
          p,
          c,
          a,
          tc,
          embedDelpl,
          embedInDelpl,
          pool,
          ask,
          state.focus(certL),
          defect,
          judge.contramap(embed.wrapDelegsFailed),
          toldIn(events)(embed.wrapDelegsEvent)
        )
      )
      _ <- judge.nest(
        utxow.utxowTransition(
          UtxoEnv[E](env.ledgerSlotNo, pp, certState),
          stAnnTx,
          context,
          verdicts,
          decoder
        )(using
          state.focus(utxoL),
          judge.contramap(embed.wrapUtxowFailed),
          toldIn(events)(embed.wrapUtxowEvent)
        )
      )
    yield ()

/** Conway's LEDGER (`Conway/Rules/Ledger.hs`, cardano-ledger f649f975). */
object ConwayLedger:
  /** `shelleyToConwayLedgerPredFailure` (`Conway/Rules/Ledger.hs:189-196`, cardano-ledger
    * f649f975): DELEGS's failure, which the reference calls impossible in Conway (`error`), has no
    * value where the era has no DELEGS ([[DelegsPredFailure]]), which `void` witnesses.
    */
  def shelleyToConwayLedgerPredFailure[E <: EraTag](failure: ShelleyLedgerPredFailure[E])(using
      void: DelegsPredFailure[E] =:= Nothing
  ): ConwayLedgerPredFailure[E] = failure match
    case ShelleyLedgerPredFailure.UtxowFailure(x)  => ConwayLedgerPredFailure.ConwayUtxowFailure(x)
    case ShelleyLedgerPredFailure.DelegsFailure(x) => void(x)
    case ShelleyLedgerPredFailure.ShelleyWithdrawalsMissingAccounts(x) =>
      ConwayLedgerPredFailure.ConwayWithdrawalsMissingAccounts(x)
    case ShelleyLedgerPredFailure.ShelleyIncompleteWithdrawals(x) =>
      ConwayLedgerPredFailure.ConwayIncompleteWithdrawals(x)

  /** `validateTreasuryValue` (`Conway/Rules/Ledger.hs:442-454`, cardano-ledger f649f975), of a body
    * of either level: its failure the constructor it reports, so that SUBLEDGER's injection over
    * the constructors it reaches serves it (Dijkstra's `SubLedger.hs:260`, cardano-ledger
    * 9df9f98c).
    */
  def validateTreasuryValue[E <: EraTag, L <: TxLevel](body: TxBody[L, E], treasury: Coin)(using
      b: ConwayEraTxBody[E],
      l: b.Level[L]
  ): Test[ConwayLedgerPredFailure.ConwayTreasuryValueMismatch[E]] =
    b.currentTreasuryValue[L](body)
      .fold(Test.pass[ConwayLedgerPredFailure.ConwayTreasuryValueMismatch[E]])(submitted =>
        Test.failureUnless(
          submitted == treasury,
          new ConwayLedgerPredFailure.ConwayTreasuryValueMismatch[E](Mismatch(submitted, treasury))
        )
      )

  /** `validateRefScriptSize` (`Conway/Rules/Ledger.hs:456-471`, cardano-ledger f649f975): the size
    * and the limit compared as the reference's 64-bit `Int` (`fromIntegral @Word32 @Int`).
    */
  def validateRefScriptSize[E <: EraTag, L <: TxLevel](
      pp: PParams[E],
      utxo: UTxO[E],
      tx: Tx[L, E]
  )(using
      t: EraTx[E],
      b: BabbageEraTxBody[E],
      p: ConwayEraPParams[E],
      l: t.bodyOf.Level[L],
      lb: b.Level[L]
  ): Test[ConwayLedgerPredFailure[E]] =
    val totalRefScriptSize = ConwayUTxO.txNonDistinctRefScriptsSize[E, L](utxo, tx)
    val maxRefScriptSizePerTx = p.ppMaxRefScriptSizePerTxG.get(pp).value.toLong
    Test.failureUnless(
      totalRefScriptSize <= maxRefScriptSizePerTx,
      ConwayLedgerPredFailure.ConwayTxRefScriptsSizeTooBig(
        Mismatch(totalRefScriptSize, maxRefScriptSizePerTx)
      )
    )

  /** `validateWithdrawalsDelegated` (`Conway/Rules/Ledger.hs:473-488`, cardano-ledger f649f975):
    * the key hashes of the accounts withdrawn from, in the withdrawals' order (`Map.toList` of
    * `AccountAddress` keys), that do not delegate to a DRep in `accounts`.
    */
  def validateWithdrawalsDelegated[E <: EraTag](
      accounts: xyz.kd5ujc.scarab.ledger.state.Accounts[E],
      withdrawals: Withdrawals
  )(using a: ConwayEraAccounts[E]): Test[ConwayLedgerPredFailure[E]] =
    val wdrlsKeyHashes = withdrawals.unWithdrawals.keys.toVector.collect {
      case AccountAddress(_, AccountId(Credential.KeyHashObj(kh))) => kh
    }
    val nonExistentDelegations = wdrlsKeyHashes.filter(keyHash =>
      EraAccounts
        .lookupAccountState[E](Credential.KeyHashObj(keyHash), accounts)
        .flatMap(a.dRepDelegationAccountStateL.get)
        .isEmpty
    )
    Test.failureOnJust(NonEmptyList.fromList(nonExistentDelegations.toList))(
      ConwayLedgerPredFailure.ConwayWdrlNotDelegatedToDRep(_)
    )

  /** `conwayLedgerTransitionTRC` (`Conway/Rules/Ledger.hs:350-440`, cardano-ledger f649f975). For a
    * transaction whose scripts pass: the treasury value, the reference scripts' size and, after the
    * bootstrap phase, the delegation of the accounts withdrawn from, from the certificate state
    * before the certificates; where the build moves them to LEDGER ([[WithdrawalsRule]]), the
    * withdrawals' test, the DReps' expiries and the accounts drained; CERTS on the certificates;
    * GOV on the proposals and votes with the certificate state after CERTS. Then, for every
    * transaction, UTXOW, with the certificate state before the transaction in its environment, as
    * its refunds are computed from it. Every sub-rule runs whatever was recorded before it.
    *
    * The proposals are the era's, in their own capability beside the ledger state (`proposals`),
    * which GOV judges and leaves and whose committee's actions CERTS reads (`proposalsWithPurpose
    * grCommitteeL`, `:367-370`), each as the node records it ([[ProposalsRecord.storedAction]]):
    * the caller holds them, read from the node's record once for a block ([[ConwayBlockRun]]), or
    * on every read and write for one transaction ([[ProposalsRecord.stateful]]). The epoch is the
    * environment's, or the slot's by the geometry of `Globals` (`epochOf`), which is total, where
    * the reference's `epochFromSlot` (`Slot.hs:66-69`, cardano-ledger f649f975) reads the epoch
    * information of its `Globals` and fails outside a bounded history: the two agree within the
    * history. UTXOW's arguments are UTXOW's ([[BabbageUtxow.babbageUtxowTransition]]), its UTXO
    * Conway's ([[UtxoRule.conway]], whose events are Alonzo's, `utxoEvent`), made with the
    * capabilities that UTXO alone reads.
    */
  def conwayLedgerTransition[F[_]: Monad, E <: EraTag](
      env: LedgerEnv[E],
      stAnnTx: StAnnTx[TxLevel.Top, E],
      context: UtxoContext[E],
      verdicts: Verdicts,
      decoder: ScriptDecoder[Id]
  )(using
      e: EraUTxO[E],
      t: AlonzoEraTx[E],
      b: ConwayEraTxBody[E],
      c: ConwayEraCertState[E],
      w: AlonzoEraTxWits[E],
      pa: AlonzoEraPParams[E],
      pb: BabbageEraPParams[E],
      pc: ConwayEraPParams[E],
      tc: ConwayEraTxCert[E],
      k: EraStake[E],
      s: StoredTxOut[E],
      v: Value[E] =:= MultiAssetValue,
      u: AlonzoEraUTxO[E],
      sc: ConwayEraScript[E],
      era: Era[E],
      needed: ScriptsNeeded[E] =:= AlonzoScriptsNeeded[E],
      cached: StAnnTxCache[E] =:= Map[xyz.kd5ujc.scarab.codec.Bytes, SupportedPlutusRunnable[E]],
      cert: TxCert[E] =:= ConwayTxCert,
      gs: GovState[E] =:= ConwayGovState,
      record: ProposalsRecord[E],
      allegra: InjectUtxoFailure[AllegraUtxoPredFailure[E], E],
      alonzo: InjectUtxoFailure[AlonzoUtxoPredFailure[E], E],
      babbage: InjectUtxoFailure[BabbageUtxoPredFailure[E], E],
      utxos: InjectAlonzoUtxos[E],
      embedUtxos: EmbedUtxosInUtxo[E],
      shelleyW: InjectUtxowFailure[ShelleyUtxowPredFailure[E], E],
      alonzoW: InjectUtxowFailure[AlonzoUtxowPredFailure[E], E],
      babbageW: InjectUtxowFailure[BabbageUtxowPredFailure[E], E],
      embedUtxo: EmbedUtxoInUtxow[E],
      embedCerts: EmbedCertInCerts[E],
      embedCert: EmbedInCert[E],
      injectCerts: InjectCertsFailure[ConwayCertsPredFailure[E], E],
      certsBase: CertsBaseCase[E],
      deleg: InjectDeleg[E],
      pool: InjectPool[E],
      govCert: InjectGovCert[E],
      gov: InjectGov[E],
      injectLedger: InjectLedgerFailure[ConwayLedgerPredFailure[E], E],
      injectShelley: InjectLedgerFailure[ShelleyLedgerPredFailure[E], E],
      embed: EmbedInLedger[E],
      ask: Ask[F, Globals],
      state: Stateful[F, LedgerState[E]],
      judge: Judge[F, LedgerPredFailure[E]],
      events: Tell[F, Chain[LedgerEvent[E]]],
      evaluator: ScriptEvaluator[F],
      unavailable: Raise[F, ScriptVerdictUnavailable],
      deferral: Phase2Deferral[F, E],
      stateDefect: Raise[F, UtxoStateDefect],
      defect: Raise[F, LedgerDefect],
      govDefect: Raise[F, GovDefect],
      proposals: Stateful[F, Proposals[E]],
      stored: StoredOutputs[F, E],
      utxoEvent: UtxoEvent[E] =:= AlonzoUtxoEvent[E]
  ): F[Unit] =
    given acc: ConwayEraAccounts[E] = c.accountsOf
    val top = t.bodyOf.top
    val tx = t.txStAnnTx[TxLevel.Top](stAnnTx)(using top)
    val txBody = t.body[TxLevel.Top](tx)(using top)
    val pp = env.ledgerPp
    val pv = pc.ppProtocolVersionL.get(pp)
    val certL = LedgerState.cert[E]
    val utxoL = LedgerState.utxo[E]
    val accountsL = c.certDStateL.andThen(
      xyz.kd5ujc.scarab.ledger.state.DState.accounts[
        xyz.kd5ujc.scarab.ledger.state.Accounts[E]
      ]
    )
    val withdrawals = b.withdrawals[TxLevel.Top](txBody)(using b.top)
    def test(t: Test[ConwayLedgerPredFailure[E]]): F[Unit] =
      Sts.runTest[F, LedgerPredFailure[E]](t.leftMap(_.map(injectLedger.injectFailure)))
    def valid(certState: CertState[E], utxoState: UTxOState[E], curEpochNo: EpochNo): F[Unit] =
      val govState = gs(utxoState.gov)
      val committee = govState.committee
      val accounts = accountsL.get(certState)
      for
        // `proposalsWithPurpose grCommitteeL proposals`: the actions of the committee's purpose,
        // of the proposals before the transaction
        before <- proposals.get
        committeeProposals = Proposals
          .proposalsWithPurpose[E, GovActionPurpose.Committee](GovRelation.grCommitteeL, before)
          .valuesIterator
          .map(gas => gas.gasId -> record.storedAction(gas))
          .toMap
        globals <- ask.ask[Globals]
        _ <- test(
          validateTreasuryValue[E, TxLevel.Top](txBody, env.ledgerAccount.treasury)(using b, b.top)
        )
        utxo <- stored.readAt(utxoState.utxo.utxo, b.allInputs(txBody))
        _ <- test(validateRefScriptSize[E, TxLevel.Top](pp, utxo, tx)(using t, b, pc, top, b.top))
        _ <-
          if ConwayEra.hardforkConwayBootstrapPhase(pv) then Monad[F].unit
          else test(validateWithdrawalsDelegated[E](accounts, withdrawals))
        // `hardforkConwayMoveWithdrawalsAndDRepChecksToLedgerRule` of the build the judgment
        // follows (`Conway/Era.hs:283-284`, cardano-ledger f649f975; at every version at 29a7d656
        // and 9df9f98c, `Conway/Rules/Ledger.hs:397-403` at 29a7d656)
        _ <-
          if !WithdrawalsRule.of(globals.ledger.referenceBuild).inLedger(pv) then Monad[F].unit
          else
            for
              _ <- ShelleyLedger.testIncompleteAndMissingWithdrawals[F, E](accounts, withdrawals)(
                using
                Monad[F],
                c.accountsOf,
                injectShelley,
                ask,
                judge
              )
              voted <- vocabDefect[F, CertState[E]](
                CERTS.updateVotingDRepExpiries[E, TxLevel.Top](
                  tx,
                  curEpochNo,
                  PParams.lensHKD[E].andThen(pc.hkdDRepActivityL[Identity]).get(pp),
                  CERTS.updateDormantDRepExpiries[E, TxLevel.Top](tx, curEpochNo, certState)(using
                    t,
                    b,
                    c,
                    top,
                    b.top
                  )
                )(using t, b, c, top, b.top)
              )
              _ <- state.modify(
                certL.modify(_ =>
                  accountsL.modify(EraAccounts.drainAccounts[E](withdrawals, _))(voted)
                )
              )
            yield ()
        // Conway's CERT raises nothing of its own: `Raise` is contravariant in its error, so the
        // defects' capability is also one of `Nothing`
        _ <- judge.nest(
          CERTS.conwayCertsTransition[E, Nothing, F](
            CertsEnv[E](tx, pp, curEpochNo, committee, committeeProposals),
            b.certs[TxLevel.Top](txBody)(using b.top)
          )(using
            Monad[F],
            t,
            b,
            pc,
            c,
            embedCerts,
            CertRule.conway[E](using cert, pc, c, embedCert, deleg, pool, govCert),
            certsBase,
            injectCerts,
            ask,
            state.focus(certL),
            defect,
            defect,
            judge.contramap(embed.wrapCertsFailed),
            toldIn(events)(embed.wrapCertsEvent)
          )
        )
        certStateAfterCERTS <- state.inspect(certL.get)
        txId <- vocabDefect[F, Hash32](Hash32.fromBytes(b.id[TxLevel.Top](txBody)(using b.top)))
        guardrails <- vocabDefect[F, Option[ScriptHash]](
          govState.constitution.script.traverse(ScriptHash.fromBytes)
        )
        _ <- judge.nest(
          ConwayGov.conwayGovTransition[F, E](
            GovEnv[E](txId, curEpochNo, pp, guardrails, certStateAfterCERTS, committee),
            GovSignal[E](
              b.votingProcedures[TxLevel.Top](txBody)(using b.top),
              b.proposalProcedures[TxLevel.Top](txBody)(using b.top),
              b.certs[TxLevel.Top](txBody)(using b.top)
            ),
            context.netId
          )(using
            Monad[F],
            pc,
            c,
            tc,
            gov,
            proposals,
            judge.contramap(embed.wrapGovFailed),
            toldIn(events)(embed.wrapGovEvent),
            govDefect
          )
        )
      yield ()
    for
      globals <- ask.ask[Globals]
      curEpochNo <- env.ledgerEpochNo.fold(
        vocabDefect[F, EpochNo](EpochNo.fromBigInt(globals.epochOf(env.ledgerSlotNo)))
      )(Monad[F].pure)
      before <- state.get
      _ <- t.isValid(tx) match
        case IsPhase2Valid.Phase2Valid   => valid(before.cert, before.utxo, curEpochNo)
        case IsPhase2Valid.Phase2Invalid => Monad[F].unit
      // UTXOW with the certificate state before the transaction in its environment, so its
      // refunds are computed from it (`Conway/Rules/Ledger.hs:428-439`, cardano-ledger f649f975)
      _ <- judge.nest(
        BabbageUtxow.babbageUtxowTransition[F, E](
          UtxoEnv[E](env.ledgerSlotNo, pp, before.cert),
          stAnnTx,
          context,
          verdicts,
          decoder
        )(using
          Monad[F],
          e,
          t,
          b,
          w,
          pa,
          u,
          sc,
          era,
          needed,
          cached,
          shelleyW,
          alonzoW,
          babbageW,
          embedUtxo,
          UtxoRule.conway[F, E](using
            Monad[F],
            e,
            t,
            b,
            c,
            w,
            pa,
            pb,
            k,
            s,
            v,
            u,
            allegra,
            alonzo,
            babbage,
            utxos,
            embedUtxos,
            evaluator,
            unavailable,
            deferral,
            stateDefect,
            stored,
            utxoEvent
          ),
          state.focus(utxoL),
          judge.contramap(embed.wrapUtxowFailed),
          toldIn(events)(embed.wrapUtxowEvent),
          defect,
          stored
        )
      )
    yield ()

/** LEDGERS: the fold every era's runs; Shelley's (`Shelley/Rules/Ledgers.hs`, cardano-ledger
  * f649f975), the LEDGERS of Shelley, Allegra and Mary; and Conway's (`Conway/Era.hs:244`) and
  * Dijkstra's ([[DijkstraLedgers]]), Babbage's `LEDGERS` both (`Babbage/Rules/Ledgers.hs`) with
  * Shelley's failures and events.
  */
object ShelleyLedgers:
  /** The fold of Babbage's `ledgersTransition` (`Babbage/Rules/Ledgers.hs:124-142`, cardano-ledger
    * f649f975, the same at 9df9f98c): the transactions in order, each annotated by the era's
    * `mkStAnnTx` (`annotate`) against the UTxO set the rule then judges it on and the cache the
    * annotation before left (`cacheStAnnTxG`), the first against `emptyCache` (`mempty`), and
    * judged by the era's LEDGER (`ledger`) as a sub-rule with its index (`zip [minBound ..]`, so no
    * more than a `TxIx` numbers: [[TxIx.enumerate]]) and the environment's slot, epoch, parameters
    * and chain accounts. The UTxO set a transaction is annotated against is the stored outputs of
    * its inputs, collateral and reference inputs ([[EraTxBody.allInputs]]), every output the
    * annotation reads, read into the era; one the era does not read is raised
    * ([[UtxoStateDefect]]). `ledger` runs with its failures and events embedded by the caller
    * ([[EmbedLedgerInLedgers]]).
    */
  def ledgersFold[F[_]: Monad, E <: EraTag](
      env: LedgersEnv[E],
      txs: Vector[Tx[TxLevel.Top, E]],
      emptyCache: StAnnTxCache[E]
  )(annotate: (UTxO[E], StAnnTxCache[E], Tx[TxLevel.Top, E]) => StAnnTx[TxLevel.Top, E])(
      ledger: (LedgerEnv[E], StAnnTx[TxLevel.Top, E]) => F[Unit]
  )(using
      t: EraTx[E],
      state: Stateful[F, LedgerState[E]],
      judge: Judge[F, LedgersPredFailure[E]],
      stored: StoredOutputs[F, E]
  ): F[Unit] =
    TxIx
      .enumerate(txs)
      .foldLeftM(emptyCache) { case (cache, (tx, ix)) =>
        for
          current <- state.get
          txBody = t.body[TxLevel.Top](tx)(using t.bodyOf.top)
          utxo <- stored.readAt(current.utxo.utxo.utxo, t.bodyOf.allInputs(txBody))
          stAnnTx = annotate(utxo, cache, tx)
          _ <- judge.nest(
            ledger(
              LedgerEnv[E](
                env.ledgersSlotNo,
                Some(env.ledgersEpochNo),
                ix,
                env.ledgersPp,
                env.ledgersAccount
              ),
              stAnnTx
            )
          )
        yield t.cacheStAnnTx[TxLevel.Top](stAnnTx)(using t.bodyOf.top)
      }
      .void

  /** Babbage's `ledgersTransition` (`Babbage/Rules/Ledgers.hs:124-142`, cardano-ledger f649f975) at
    * Conway ([[ledgersFold]]): each transaction annotated by `mkStAnnTx`, here Alonzo's
    * [[AlonzoStAnnTx.mkAlonzoStAnnTx]] with the cache the one before left, its epoch information
    * and system start `slotToPOSIXTime`, and judged by Conway's LEDGER, its failures and events
    * embedded ([[EmbedLedgerInLedgers]]). Its contexts are those made `ahead` of the rules where
    * they are its collection ([[ContextInputs.collected]], #1499).
    */
  def ledgersTransition[F[_]: Monad, E <: EraTag](
      env: LedgersEnv[E],
      txs: Vector[Tx[TxLevel.Top, E]],
      utxoContext: UtxoContext[E],
      verdicts: Verdicts,
      decoder: ScriptDecoder[Id],
      slotToPOSIXTime: BigInt => Either[TranslationError, BigInt],
      ahead: ContextsAhead[E] = ContextsAhead.none[E]
  )(using
      e: EraUTxO[E],
      t: AlonzoEraTx[E],
      b: ConwayEraTxBody[E],
      c: ConwayEraCertState[E],
      w: AlonzoEraTxWits[E],
      pa: AlonzoEraPParams[E],
      pb: BabbageEraPParams[E],
      pc: ConwayEraPParams[E],
      tc: ConwayEraTxCert[E],
      k: EraStake[E],
      s: StoredTxOut[E],
      v: Value[E] =:= MultiAssetValue,
      u: AlonzoEraUTxO[E],
      era: Era[E],
      needed: ScriptsNeeded[E] =:= AlonzoScriptsNeeded[E],
      cached: StAnnTxCache[E] =:= Map[xyz.kd5ujc.scarab.codec.Bytes, SupportedPlutusRunnable[E]],
      cert: TxCert[E] =:= ConwayTxCert,
      gs: GovState[E] =:= ConwayGovState,
      record: ProposalsRecord[E],
      allegra: InjectUtxoFailure[AllegraUtxoPredFailure[E], E],
      alonzo: InjectUtxoFailure[AlonzoUtxoPredFailure[E], E],
      babbage: InjectUtxoFailure[BabbageUtxoPredFailure[E], E],
      utxos: InjectAlonzoUtxos[E],
      embedUtxos: EmbedUtxosInUtxo[E],
      shelleyW: InjectUtxowFailure[ShelleyUtxowPredFailure[E], E],
      alonzoW: InjectUtxowFailure[AlonzoUtxowPredFailure[E], E],
      babbageW: InjectUtxowFailure[BabbageUtxowPredFailure[E], E],
      embedUtxo: EmbedUtxoInUtxow[E],
      embedCerts: EmbedCertInCerts[E],
      embedCert: EmbedInCert[E],
      injectCerts: InjectCertsFailure[ConwayCertsPredFailure[E], E],
      certsBase: CertsBaseCase[E],
      deleg: InjectDeleg[E],
      pool: InjectPool[E],
      govCert: InjectGovCert[E],
      gov: InjectGov[E],
      injectLedger: InjectLedgerFailure[ConwayLedgerPredFailure[E], E],
      injectShelley: InjectLedgerFailure[ShelleyLedgerPredFailure[E], E],
      embed: EmbedInLedger[E],
      ask: Ask[F, Globals],
      state: Stateful[F, LedgerState[E]],
      judge: Judge[F, LedgersPredFailure[E]],
      events: Tell[F, Chain[LedgersEvent[E]]],
      evaluator: ScriptEvaluator[F],
      unavailable: Raise[F, ScriptVerdictUnavailable],
      deferral: Phase2Deferral[F, E],
      stateDefect: Raise[F, UtxoStateDefect],
      defect: Raise[F, LedgerDefect],
      govDefect: Raise[F, GovDefect],
      proposals: Stateful[F, Proposals[E]],
      scripts: ConwayEraScript[E],
      plutusContext: EraPlutusContext[E],
      annotated: AlonzoStAnnTx[E] =:= StAnnTx[TxLevel.Top, E],
      embedLedger: EmbedLedgerInLedgers[E],
      stored: StoredOutputs[F, E],
      utxoEvent: UtxoEvent[E] =:= AlonzoUtxoEvent[E]
  ): F[Unit] =
    given Judge[F, LedgerPredFailure[E]] = judge.contramap(embedLedger.wrapFailed)
    given Tell[F, Chain[LedgerEvent[E]]] = toldIn(events)(embedLedger.wrapEvent)
    ledgersFold[F, E](env, txs, cached.flip(Map.empty))((utxo, cache, tx) =>
      annotated(
        AlonzoStAnnTx
          .mkAlonzoStAnnTx[E](slotToPOSIXTime, env.ledgersPp, utxo, cached(cache), tx, ahead)(using
            pa,
            t,
            u,
            scripts,
            plutusContext,
            needed
          )
      )
    )((ledgerEnv, stAnnTx) =>
      ConwayLedger.conwayLedgerTransition[F, E](ledgerEnv, stAnnTx, utxoContext, verdicts, decoder)
    )

  /** Shelley's `ledgersTransition` (`Shelley/Rules/Ledgers.hs:185-211`, cardano-ledger f649f975;
    * `:196-222` at 9df9f98c), the LEDGERS of Shelley, Allegra and Mary (`Shelley/Era.hs:203`,
    * `Allegra/Era.hs:57`, `Mary/Era.hs:47`), over [[ledgersFold]]: each transaction annotated by
    * the era's `mkStAnnTx`, the identity at the three eras (`Shelley/API/Mempool.hs:330`,
    * `Allegra.hs:43`, `Mary.hs:49`), whose cache is `()` (`StAnnTxCache`, `mempty` at `:205`), and
    * judged by Shelley's LEDGER ([[ShelleyLedger.ledgerTransition]]), its failures and events
    * embedded ([[EmbedLedgerInLedgers]]). The epoch information and system start the reference
    * reads for the annotation (`:199-200`) go unread, as the identity reads none. Named apart from
    * [[ledgersTransition]], which is Babbage's at Conway.
    */
  def shelleyLedgersTransition[F[_]: Monad, E <: EraTag](
      env: LedgersEnv[E],
      txs: Vector[Tx[TxLevel.Top, E]],
      context: UtxoContext[E],
      verdicts: Verdicts,
      decoder: ScriptDecoder[Id]
  )(using
      t: EraTx[E],
      c: EraCertState[E],
      a: ShelleyEraAccounts[E],
      p: EraPParams[E],
      rep: IsShelleyTxCert[E],
      tc: ShelleyEraTxCertToBabbage[E],
      embedDelpl: EmbedDelplInDelegs[E],
      embedInDelpl: EmbedInDelpl[E],
      pool: InjectPool[E],
      annotated: Tx[TxLevel.Top, E] =:= StAnnTx[TxLevel.Top, E],
      cache: StAnnTxCache[E] =:= Unit,
      utxow: UtxowRule[F, E],
      injectShelley: InjectLedgerFailure[ShelleyLedgerPredFailure[E], E],
      embed: EmbedInShelleyLedger[E],
      embedLedger: EmbedLedgerInLedgers[E],
      ask: Ask[F, Globals],
      state: Stateful[F, LedgerState[E]],
      judge: Judge[F, LedgersPredFailure[E]],
      events: Tell[F, Chain[LedgersEvent[E]]],
      defect: Raise[F, LedgerDefect],
      stored: StoredOutputs[F, E]
  ): F[Unit] =
    given Judge[F, LedgerPredFailure[E]] = judge.contramap(embedLedger.wrapFailed)
    given Tell[F, Chain[LedgerEvent[E]]] = toldIn(events)(embedLedger.wrapEvent)
    ledgersFold[F, E](env, txs, cache.flip(()))((_, _, tx) => annotated(tx))((ledgerEnv, stAnnTx) =>
      ShelleyLedger.ledgerTransition[F, E](ledgerEnv, stAnnTx, context, verdicts, decoder)
    )

/** Alonzo's LEDGER (`Alonzo/Rules/Ledger.hs`, cardano-ledger f649f975), which Babbage's LEDGER runs
  * too (`transitionRules = [Alonzo.ledgerTransition @LEDGER]`, `Babbage/Rules/Ledger.hs:108`).
  */
object AlonzoLedger:
  /** `ledgerTransition` (`Alonzo/Rules/Ledger.hs:90-139`, cardano-ledger f649f975; `:93-142` at
    * 9df9f98c), generic in its era over the reference's classes. For a transaction whose scripts
    * pass (`isPhase2ValidTxL == Phase2Valid`): the withdrawals' test on the accounts of the
    * certificate state before the transaction (`testIncompleteAndMissingWithdrawals`), then DELEGS
    * on the certificates, from that state with the withdrawn accounts drained (`drainAccounts`), as
    * a sub-rule, its failures and events embedded ([[EmbedInShelleyLedger]]). A transaction whose
    * scripts fail runs neither, and its certificate state stays. Then, for every transaction, the
    * era's UTXOW (`trans @(EraRule "UTXOW" era)`, [[UtxowRule]]) with the certificate state before
    * the transaction in its environment, neither drained nor changed by DELEGS, as its refunds and
    * the genesis delegates of its MIR quorum come from it. Every sub-rule runs whatever was
    * recorded before it.
    *
    * The epoch is the environment's, or the slot's by the geometry of `Globals`, as Conway's
    * ([[ConwayLedger.conwayLedgerTransition]]). DELEGS's slot is the environment's as a `SlotNo`,
    * the reference's `Word64`; one outside it is raised as the node's defect, before any rule runs.
    */
  def ledgerTransition[F[_]: Monad, E <: EraTag](
      env: LedgerEnv[E],
      stAnnTx: StAnnTx[TxLevel.Top, E],
      context: UtxoContext[E],
      verdicts: Verdicts,
      decoder: ScriptDecoder[Id]
  )(using
      t: AlonzoEraTx[E],
      c: EraCertState[E],
      a: ShelleyEraAccounts[E],
      p: EraPParams[E],
      rep: IsShelleyTxCert[E],
      tc: ShelleyEraTxCertToBabbage[E],
      embedDelpl: EmbedDelplInDelegs[E],
      embedInDelpl: EmbedInDelpl[E],
      pool: InjectPool[E],
      utxow: UtxowRule[F, E],
      injectShelley: InjectLedgerFailure[ShelleyLedgerPredFailure[E], E],
      embed: EmbedInShelleyLedger[E],
      ask: Ask[F, Globals],
      state: Stateful[F, LedgerState[E]],
      judge: Judge[F, LedgerPredFailure[E]],
      events: Tell[F, Chain[LedgerEvent[E]]],
      defect: Raise[F, LedgerDefect]
  ): F[Unit] =
    val top = t.bodyOf.top
    val tx = t.txStAnnTx[TxLevel.Top](stAnnTx)(using top)
    val txBody = t.body[TxLevel.Top](tx)(using top)
    val pp = env.ledgerPp
    val certL = LedgerState.cert[E]
    val utxoL = LedgerState.utxo[E]
    val accountsL = c.certDStateL.andThen(
      xyz.kd5ujc.scarab.ledger.state.DState.accounts[
        xyz.kd5ujc.scarab.ledger.state.Accounts[E]
      ]
    )
    val withdrawals = t.bodyOf.withdrawals[TxLevel.Top](txBody)(using top)
    // `Alonzo/Rules/Ledger.hs:119-130` (cardano-ledger f649f975)
    def valid(certState: CertState[E], slot: SlotNo, curEpochNo: EpochNo): F[Unit] =
      for
        _ <- ShelleyLedger.testIncompleteAndMissingWithdrawals[F, E](
          accountsL.get(certState),
          withdrawals
        )(using Monad[F], a, injectShelley, ask, judge)
        _ <- state.modify(
          certL.replace(accountsL.modify(EraAccounts.drainAccounts[E](withdrawals, _))(certState))
        )
        _ <- judge.nest(
          DELEGS.delegsTransition[E, F](
            DelegsEnv[E](slot, curEpochNo, env.ledgerIx, pp, tx, env.ledgerAccount),
            t.bodyOf.certs[TxLevel.Top](txBody)(using top)
          )(using
            Monad[F],
            rep,
            p,
            c,
            a,
            tc,
            embedDelpl,
            embedInDelpl,
            pool,
            ask,
            state.focus(certL),
            defect,
            judge.contramap(embed.wrapDelegsFailed),
            toldIn(events)(embed.wrapDelegsEvent)
          )
        )
      yield ()
    for
      globals <- ask.ask[Globals]
      slot <- vocabDefect[F, SlotNo](SlotNo.fromBigInt(env.ledgerSlotNo))
      curEpochNo <- env.ledgerEpochNo.fold(
        vocabDefect[F, EpochNo](EpochNo.fromBigInt(globals.epochOf(env.ledgerSlotNo)))
      )(Monad[F].pure)
      before <- state.get
      _ <- t.isValid(tx) match
        case IsPhase2Valid.Phase2Valid   => valid(before.cert, slot, curEpochNo)
        case IsPhase2Valid.Phase2Invalid => Monad[F].unit
      // `Alonzo/Rules/Ledger.hs:132-138` (cardano-ledger f649f975)
      _ <- judge.nest(
        utxow.utxowTransition(
          UtxoEnv[E](env.ledgerSlotNo, pp, before.cert),
          stAnnTx,
          context,
          verdicts,
          decoder
        )(using
          state.focus(utxoL),
          judge.contramap(embed.wrapUtxowFailed),
          toldIn(events)(embed.wrapUtxowEvent)
        )
      )
    yield ()

/** Alonzo's LEDGERS (`Alonzo/Rules/Ledgers.hs`, cardano-ledger f649f975) and Babbage's
  * (`Babbage/Rules/Ledgers.hs`), each over the fold of [[ShelleyLedgers.ledgersFold]] and Alonzo's
  * LEDGER ([[AlonzoLedger.ledgerTransition]]), Shelley's failures and events
  * (`Shelley/Rules/Ledgers.hs`). They differ in the epoch information their transactions are
  * annotated through: Alonzo's extends it linearly from the environment's slot, Babbage's takes it
  * as it is.
  */
object AlonzoLedgers:
  /** The fold of both eras' LEDGERS: each transaction annotated by `mkStAnnTx`, Alonzo's
    * [[AlonzoStAnnTx.mkAlonzoStAnnTx]] at both eras (`Alonzo.hs:82`, `Babbage.hs:65`,
    * cardano-ledger f649f975), through `clock`, with the cache the one before left, and judged by
    * Alonzo's LEDGER, its failures and events embedded ([[EmbedLedgerInLedgers]]). Its contexts are
    * those made `ahead` of the rules where they are its collection ([[ContextInputs.collected]],
    * #1499).
    */
  private[era] def ledgersThrough[F[_]: Monad, E <: EraTag](
      env: LedgersEnv[E],
      txs: Vector[Tx[TxLevel.Top, E]],
      context: UtxoContext[E],
      verdicts: Verdicts,
      decoder: ScriptDecoder[Id],
      clock: PosixClock,
      ahead: ContextsAhead[E] = ContextsAhead.none[E]
  )(using
      t: AlonzoEraTx[E],
      c: EraCertState[E],
      a: ShelleyEraAccounts[E],
      p: EraPParams[E],
      rep: IsShelleyTxCert[E],
      tc: ShelleyEraTxCertToBabbage[E],
      embedDelpl: EmbedDelplInDelegs[E],
      embedInDelpl: EmbedInDelpl[E],
      pool: InjectPool[E],
      pa: AlonzoEraPParams[E],
      u: AlonzoEraUTxO[E],
      scripts: AlonzoEraScript[E],
      plutusContext: EraPlutusContext[E],
      needed: ScriptsNeeded[E] =:= AlonzoScriptsNeeded[E],
      cached: StAnnTxCache[E] =:= Map[xyz.kd5ujc.scarab.codec.Bytes, SupportedPlutusRunnable[E]],
      annotated: AlonzoStAnnTx[E] =:= StAnnTx[TxLevel.Top, E],
      utxow: UtxowRule[F, E],
      injectShelley: InjectLedgerFailure[ShelleyLedgerPredFailure[E], E],
      embed: EmbedInShelleyLedger[E],
      embedLedger: EmbedLedgerInLedgers[E],
      ask: Ask[F, Globals],
      state: Stateful[F, LedgerState[E]],
      judge: Judge[F, LedgersPredFailure[E]],
      events: Tell[F, Chain[LedgersEvent[E]]],
      defect: Raise[F, LedgerDefect],
      stored: StoredOutputs[F, E]
  ): F[Unit] =
    given Judge[F, LedgerPredFailure[E]] = judge.contramap(embedLedger.wrapFailed)
    given Tell[F, Chain[LedgerEvent[E]]] = toldIn(events)(embedLedger.wrapEvent)
    ShelleyLedgers.ledgersFold[F, E](env, txs, cached.flip(Map.empty))((utxo, cache, tx) =>
      annotated(
        AlonzoStAnnTx
          .mkAlonzoStAnnTx[E](clock.posix, env.ledgersPp, utxo, cached(cache), tx, ahead)(using
            pa,
            t,
            u,
            scripts,
            plutusContext,
            needed
          )
      )
    )((ledgerEnv, stAnnTx) =>
      AlonzoLedger.ledgerTransition[F, E](ledgerEnv, stAnnTx, context, verdicts, decoder)
    )

  /** `alonzoLedgersTransition` (`Alonzo/Rules/Ledgers.hs:108-138`, cardano-ledger f649f975, the
    * same at 9df9f98c): [[ledgersThrough]] with the epoch information of `Globals` (here UTXO's
    * context, `epochInfo` from its `systemStart`, as UTXO's forecast reads them) extended linearly
    * from the environment's slot, `unsafeLinearExtendEpochInfo slot ei` (`:129`,
    * [[PosixClock.Extended]]), so that no end of a validity interval is past the horizon there.
    */
  def alonzoLedgersTransition[F[_]: Monad](
      env: LedgersEnv[Alonzo],
      txs: Vector[Tx[TxLevel.Top, Alonzo]],
      context: UtxoContext[Alonzo],
      verdicts: Verdicts,
      decoder: ScriptDecoder[Id],
      ahead: ContextsAhead[Alonzo] = ContextsAhead.none[Alonzo]
  )(using
      UtxowRule[F, Alonzo],
      Ask[F, Globals],
      Stateful[F, LedgerState[Alonzo]],
      Judge[F, LedgersPredFailure[Alonzo]],
      Tell[F, Chain[LedgersEvent[Alonzo]]],
      Raise[F, LedgerDefect],
      StoredOutputs[F, Alonzo]
  ): F[Unit] =
    ledgersThrough[F, Alonzo](
      env,
      txs,
      context,
      verdicts,
      decoder,
      PosixClock.Extended(
        env.ledgersSlotNo,
        PosixClock.Forecast(context.systemStart, context.epochInfo)
      ),
      ahead
    )

/** Babbage's LEDGERS at Babbage (`Babbage/Rules/Ledgers.hs`, cardano-ledger f649f975). */
object BabbageLedgers:
  /** `ledgersTransition` (`Babbage/Rules/Ledgers.hs:112-142`, cardano-ledger f649f975, the same at
    * 9df9f98c) at Babbage: [[AlonzoLedgers.ledgersThrough]] with the epoch information of `Globals`
    * as it is (`mkStAnnTx ei sysStart`, `:133`), UTXO's context's, so that an end of a validity
    * interval past its horizon has no time.
    */
  def ledgersTransition[F[_]: Monad](
      env: LedgersEnv[Babbage],
      txs: Vector[Tx[TxLevel.Top, Babbage]],
      context: UtxoContext[Babbage],
      verdicts: Verdicts,
      decoder: ScriptDecoder[Id],
      ahead: ContextsAhead[Babbage] = ContextsAhead.none[Babbage]
  )(using
      UtxowRule[F, Babbage],
      Ask[F, Globals],
      Stateful[F, LedgerState[Babbage]],
      Judge[F, LedgersPredFailure[Babbage]],
      Tell[F, Chain[LedgersEvent[Babbage]]],
      Raise[F, LedgerDefect],
      StoredOutputs[F, Babbage]
  ): F[Unit] =
    AlonzoLedgers.ledgersThrough[F, Babbage](
      env,
      txs,
      context,
      verdicts,
      decoder,
      PosixClock.Forecast(context.systemStart, context.epochInfo),
      ahead
    )
