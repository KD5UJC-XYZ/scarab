// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.engine

import cats.Foldable
import cats.data.NonEmptyChain
import cats.syntax.all.*
import scala.annotation.tailrec
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.{
  LedgerDefect,
  LedgerFailure,
  MempoolProblem,
  TranslationError,
  TxDefect
}
import xyz.kd5ujc.scarab.ledger.era.{
  AlonzoContextError,
  BabbageContextError,
  CollectError,
  ContextError
}
import xyz.kd5ujc.scarab.ledger.era.conway.ConwayContextError
import xyz.kd5ujc.scarab.ledger.era.dijkstra.DijkstraContextError
import xyz.kd5ujc.scarab.ledger.era.rules.*
import xyz.kd5ujc.scarab.ledger.state.{Alonzo, Babbage, Conway, Dijkstra, EraTag}

/** What the rules' refusals and defects say of the transaction. The rules record a few errors of
  * this build among their failures, where the reference has none, so each failure is looked at, by
  * its type: a list that holds one of them is no refusal of the reference's.
  */
private[engine] object Refusal:
  def earlier[E <: EraTag](
      era: LedgerMempoolEra[E],
      failures: NonEmptyChain[ShelleyLedgerPredFailure[E]]
  ): Either[NoVerdict, TxVerdict] =
    val ours: Option[NoVerdict] = era match
      // no failure of these eras holds a script's context
      case LedgerMempoolEra.SShelley | LedgerMempoolEra.SAllegra | LedgerMempoolEra.SMary => None
      case LedgerMempoolEra.SAlonzo  => failures.collectFirstSome(ofAlonzoLedger)
      case LedgerMempoolEra.SBabbage => failures.collectFirstSome(ofBabbageLedger)
    ours.toLeft(TxVerdict.Refused(Failures.InEarlier(era, failures)))

  def conway(
      failures: NonEmptyChain[ConwayLedgerPredFailure[Conway]]
  ): Either[NoVerdict, TxVerdict] =
    failures
      .collectFirstSome(ofConwayLedger)
      .toLeft(TxVerdict.Refused(Failures.InConway(failures)))

  /** A defect of the rules from Shelley to Babbage on the transaction `id`. */
  def earlierDefect(id: Bytes, defect: LedgerMempoolDefect): Either[NoVerdict, TxVerdict] =
    defect match
      case LedgerMempoolDefect.Ledger(cause) =>
        inadmissible(id, cause).getOrElse(Left(NoVerdict.Defect(RuleDefect.InEarlier(defect))))
      case LedgerMempoolDefect.Unavailable(_) | LedgerMempoolDefect.UtxoState(_) |
          LedgerMempoolDefect.GovStateRead(_) =>
        Left(NoVerdict.Defect(RuleDefect.InEarlier(defect)))

  /** A defect of Conway's rules on the transaction `id`. */
  def conwayDefect(id: Bytes, defect: ConwayRuleDefect): Either[NoVerdict, TxVerdict] =
    defect match
      case ConwayRuleDefect.Ledger(cause) =>
        inadmissible(id, cause).getOrElse(Left(NoVerdict.Defect(RuleDefect.InConway(defect))))
      case ConwayRuleDefect.Unavailable(_) | ConwayRuleDefect.ScriptUnavailable(_) |
          ConwayRuleDefect.UtxoState(_) | ConwayRuleDefect.Gov(_) |
          ConwayRuleDefect.ProposalsRead(_) =>
        Left(NoVerdict.Defect(RuleDefect.InConway(defect)))

  def dijkstraMempool(
      failures: NonEmptyChain[DijkstraMempoolPredFailure[Dijkstra]]
  ): Either[NoVerdict, TxVerdict] =
    failures
      .collectFirstSome {
        case DijkstraMempoolPredFailure.LedgerFailure(e)    => ofDijkstraLedger(e)
        case DijkstraMempoolPredFailure.AllInputsAreSpent() => None
        // no rule of the reference's makes one (`Dijkstra/Rules/Mempool.hs:79-122`, cardano-ledger 8261c3ff)
        case DijkstraMempoolPredFailure.MempoolFailure(problem) =>
          Some(NoVerdict.Defect(RuleDefect.Mempool(problem)))
      }
      .toLeft(TxVerdict.Refused(Failures.DijkstraMempool(failures)))

  def dijkstraLedger(
      failures: NonEmptyChain[DijkstraLedgerPredFailure[Dijkstra]]
  ): Either[NoVerdict, TxVerdict] =
    failures
      .collectFirstSome(ofDijkstraLedger)
      .toLeft(TxVerdict.Refused(Failures.DijkstraLedger(failures)))

  /** A defect of Dijkstra's rules on the transaction `id`. */
  def dijkstraDefect(id: Bytes, defect: DijkstraRuleDefect): Either[NoVerdict, TxVerdict] =
    defect match
      case DijkstraRuleDefect.Ledger(cause) =>
        inadmissible(id, cause).getOrElse(Left(NoVerdict.Defect(RuleDefect.InDijkstra(defect))))
      case DijkstraRuleDefect.Unavailable(_) | DijkstraRuleDefect.UtxoState(_) |
          DijkstraRuleDefect.Pool(_) | DijkstraRuleDefect.Gov(_) | DijkstraRuleDefect.Leios(_) |
          DijkstraRuleDefect.EndorserBlock(_) =>
        Left(NoVerdict.Defect(RuleDefect.InDijkstra(defect)))

  /** The transaction `id` holds what the reference's decoder refuses
    * ([[LedgerFailure.Undecodable]]): the transaction's fault, unless a limit of this build's
    * reader caused it, or the bytes are another transaction's.
    */
  private def inadmissible(
      id: Bytes,
      cause: LedgerDefect
  ): Option[Either[NoVerdict, TxVerdict]] = cause match
    case LedgerFailure.Undecodable(of, defect) if of == id =>
      val limit = defect match
        case TxDefect.PoolMetadata(e) => Reading.limitOf(e)
        case TxDefect.GovernanceFieldsBeforeConway | TxDefect.UnreadableProtocolVersion => None
      Some(
        limit
          .map(NoVerdict.Unreadable(_))
          .toLeft(TxVerdict.Malformed(MalformedTx.Inadmissible(id, defect)))
      )
    case LedgerFailure.Undecodable(_, _) | LedgerFailure.Unavailable(_, _, _) |
        LedgerFailure.Unverifiable(_, _) | LedgerFailure.Vocab(_) |
        LedgerFailure.StateOutOfRange(_, _) | LedgerFailure.PoolParamsLayout(_, _, _) =>
      None

  private def ofAlonzoLedger(f: ShelleyLedgerPredFailure[Alonzo]): Option[NoVerdict] = f match
    case ShelleyLedgerPredFailure.UtxowFailure(e) =>
      inAlonzoUtxow(e)(u => inAlonzoUtxo(u)(collectedIn(_)(ofAlonzoContext)))
    case ShelleyLedgerPredFailure.DelegsFailure(_) |
        ShelleyLedgerPredFailure.ShelleyWithdrawalsMissingAccounts(_) |
        ShelleyLedgerPredFailure.ShelleyIncompleteWithdrawals(_) =>
      None

  private def ofBabbageLedger(f: ShelleyLedgerPredFailure[Babbage]): Option[NoVerdict] = f match
    case ShelleyLedgerPredFailure.UtxowFailure(e) => ofBabbageUtxow(e)
    case ShelleyLedgerPredFailure.DelegsFailure(_) |
        ShelleyLedgerPredFailure.ShelleyWithdrawalsMissingAccounts(_) |
        ShelleyLedgerPredFailure.ShelleyIncompleteWithdrawals(_) =>
      None

  private def ofBabbageUtxow(f: BabbageUtxowPredFailure[Babbage]): Option[NoVerdict] = f match
    case BabbageUtxowPredFailure.AlonzoInBabbageUtxowPredFailure(e) =>
      inAlonzoUtxow(e)(ofBabbageUtxo)
    case BabbageUtxowPredFailure.UtxoFailure(e) => ofBabbageUtxo(e)
    case BabbageUtxowPredFailure.MalformedScriptWitnesses(_) |
        BabbageUtxowPredFailure.MalformedReferenceScripts(_) |
        BabbageUtxowPredFailure.ScriptIntegrityHashMismatch(_, _) =>
      None

  private def ofBabbageUtxo(f: BabbageUtxoPredFailure[Babbage]): Option[NoVerdict] = f match
    case BabbageUtxoPredFailure.AlonzoInBabbageUtxoPredFailure(e) =>
      inAlonzoUtxo(e)(collectedIn(_)(ofBabbageContext))
    case BabbageUtxoPredFailure.IncorrectTotalCollateralField(_, _) |
        BabbageUtxoPredFailure.BabbageOutputTooSmallUTxO(_) |
        BabbageUtxoPredFailure.BabbageNonDisjointRefInputs(_) =>
      None

  /** The failure of UTXO under one of Alonzo's UTXOW, if there is one, by `utxo`. */
  private def inAlonzoUtxow[E <: EraTag](f: AlonzoUtxowPredFailure[E])(
      utxo: UtxoPredFailure[E] => Option[NoVerdict]
  ): Option[NoVerdict] = f match
    case AlonzoUtxowPredFailure.ShelleyInAlonzoUtxowPredFailure(shelley) =>
      shelley match
        case ShelleyUtxowPredFailure.UtxoFailure(e) => utxo(e)
        case ShelleyUtxowPredFailure.InvalidWitnessesUTXOW(_) |
            ShelleyUtxowPredFailure.MissingVKeyWitnessesUTXOW(_) |
            ShelleyUtxowPredFailure.MissingScriptWitnessesUTXOW(_) |
            ShelleyUtxowPredFailure.ScriptWitnessNotValidatingUTXOW(_) |
            ShelleyUtxowPredFailure.MIRInsufficientGenesisSigsUTXOW(_) |
            ShelleyUtxowPredFailure.MissingTxBodyMetadataHash(_) |
            ShelleyUtxowPredFailure.MissingTxMetadata(_) |
            ShelleyUtxowPredFailure.ConflictingMetadataHash(_) |
            ShelleyUtxowPredFailure.InvalidMetadata() |
            ShelleyUtxowPredFailure.ExtraneousScriptWitnessesUTXOW(_) =>
          None
    case AlonzoUtxowPredFailure.MissingRedeemers(_) |
        AlonzoUtxowPredFailure.MissingRequiredDatums(_, _) |
        AlonzoUtxowPredFailure.NotAllowedSupplementalDatums(_, _) |
        AlonzoUtxowPredFailure.PPViewHashesDontMatch(_) |
        AlonzoUtxowPredFailure.UnspendableUTxONoDatumHash(_) |
        AlonzoUtxowPredFailure.ExtraRedeemers(_) |
        AlonzoUtxowPredFailure.ScriptIntegrityHashMismatch(_, _) =>
      None

  /** The failure of UTXOS under one of Alonzo's UTXO, if there is one, by `utxos`. */
  private def inAlonzoUtxo[E <: EraTag](f: AlonzoUtxoPredFailure[E])(
      utxos: UtxosPredFailure[E] => Option[NoVerdict]
  ): Option[NoVerdict] = f match
    case AlonzoUtxoPredFailure.UtxosFailure(e) => utxos(e)
    case AlonzoUtxoPredFailure.BadInputsUTxO(_) |
        AlonzoUtxoPredFailure.OutsideValidityIntervalUTxO(_, _) |
        AlonzoUtxoPredFailure.MaxTxSizeUTxO(_) | AlonzoUtxoPredFailure.InputSetEmptyUTxO() |
        AlonzoUtxoPredFailure.FeeTooSmallUTxO(_) | AlonzoUtxoPredFailure.ValueNotConservedUTxO(_) |
        AlonzoUtxoPredFailure.WrongNetwork(_, _) |
        AlonzoUtxoPredFailure.WrongNetworkWithdrawal(_, _) |
        AlonzoUtxoPredFailure.OutputTooSmallUTxO(_) |
        AlonzoUtxoPredFailure.OutputBootAddrAttrsTooBig(_) |
        AlonzoUtxoPredFailure.OutputTooBigUTxO(_) |
        AlonzoUtxoPredFailure.InsufficientCollateral(_, _) |
        AlonzoUtxoPredFailure.ScriptsNotPaidUTxO(_) | AlonzoUtxoPredFailure.ExUnitsTooBigUTxO(_) |
        AlonzoUtxoPredFailure.CollateralContainsNonADA(_) |
        AlonzoUtxoPredFailure.WrongNetworkInTxBody(_) | AlonzoUtxoPredFailure.OutsideForecast(_) |
        AlonzoUtxoPredFailure.TooManyCollateralInputs(_) |
        AlonzoUtxoPredFailure.NoCollateralInputs() =>
      None

  private def collectedIn[E <: EraTag](f: AlonzoUtxosPredFailure[E])(
      context: ContextError[E] => Option[NoVerdict]
  ): Option[NoVerdict] = f match
    case AlonzoUtxosPredFailure.CollectErrors(errors) => collected(errors)(context)
    case AlonzoUtxosPredFailure.ValidationTagMismatch(_, _) |
        AlonzoUtxosPredFailure.UpdateFailure(_) =>
      None

  private def collected[G[_]: Foldable, E <: EraTag](errors: G[CollectError[E]])(
      context: ContextError[E] => Option[NoVerdict]
  ): Option[NoVerdict] = errors.collectFirstSome {
    case CollectError.BadTranslation(e) => context(e)
    case CollectError.NoRedeemer(_) | CollectError.NoWitness(_) | CollectError.NoCostModel(_) =>
      None
  }

  private def ofConwayLedger(f: ConwayLedgerPredFailure[Conway]): Option[NoVerdict] = f match
    case ConwayLedgerPredFailure.ConwayUtxowFailure(e)   => ofConwayUtxow(e)
    case ConwayLedgerPredFailure.ConwayMempoolFailure(p) => ofMempool(p)
    case ConwayLedgerPredFailure.ConwayCertsFailure(_) |
        ConwayLedgerPredFailure.ConwayGovFailure(_) |
        ConwayLedgerPredFailure.ConwayWdrlNotDelegatedToDRep(_) |
        ConwayLedgerPredFailure.ConwayTreasuryValueMismatch(_) |
        ConwayLedgerPredFailure.ConwayTxRefScriptsSizeTooBig(_) |
        ConwayLedgerPredFailure.ConwayWithdrawalsMissingAccounts(_) |
        ConwayLedgerPredFailure.ConwayIncompleteWithdrawals(_) =>
      None

  /** MEMPOOL's own failures are the reference's two; the rest are the node's pool's. */
  private def ofMempool(problem: MempoolProblem): Option[NoVerdict] = problem match
    case MempoolProblem.AllInputsSpent | MempoolProblem.UnelectedCommittee(_) => None
    case MempoolProblem.Ledger(_) | MempoolProblem.ConwayRule(_) | MempoolProblem.Malformed(_) |
        MempoolProblem.Capacity(_, _, _) | MempoolProblem.NoLedger(_) |
        MempoolProblem.TooSlow(_, _, _) =>
      Some(NoVerdict.Defect(RuleDefect.Mempool(problem)))

  private def ofConwayUtxow(f: ConwayUtxowPredFailure[Conway]): Option[NoVerdict] = f match
    case ConwayUtxowPredFailure.UtxoFailure(e) => ofConwayUtxo(e)
    case ConwayUtxowPredFailure.InvalidWitnessesUTXOW(_) |
        ConwayUtxowPredFailure.MissingVKeyWitnessesUTXOW(_) |
        ConwayUtxowPredFailure.MissingScriptWitnessesUTXOW(_) |
        ConwayUtxowPredFailure.ScriptWitnessNotValidatingUTXOW(_) |
        ConwayUtxowPredFailure.MissingTxBodyMetadataHash(_) |
        ConwayUtxowPredFailure.MissingTxMetadata(_) |
        ConwayUtxowPredFailure.ConflictingMetadataHash(_) |
        ConwayUtxowPredFailure.InvalidMetadata() |
        ConwayUtxowPredFailure.ExtraneousScriptWitnessesUTXOW(_) |
        ConwayUtxowPredFailure.MissingRedeemers(_) |
        ConwayUtxowPredFailure.MissingRequiredDatums(_, _) |
        ConwayUtxowPredFailure.NotAllowedSupplementalDatums(_, _) |
        ConwayUtxowPredFailure.PPViewHashesDontMatch(_) |
        ConwayUtxowPredFailure.UnspendableUTxONoDatumHash(_) |
        ConwayUtxowPredFailure.ExtraRedeemers(_) |
        ConwayUtxowPredFailure.MalformedScriptWitnesses(_) |
        ConwayUtxowPredFailure.MalformedReferenceScripts(_) |
        ConwayUtxowPredFailure.ScriptIntegrityHashMismatch(_, _) =>
      None

  private def ofConwayUtxo(f: ConwayUtxoPredFailure[Conway]): Option[NoVerdict] = f match
    case ConwayUtxoPredFailure.UtxosFailure(e) =>
      e match
        case ConwayUtxosPredFailure.CollectErrors(errors) => collected(errors)(ofConwayContext)
        case ConwayUtxosPredFailure.ValidationTagMismatch(_, _) => None
    case ConwayUtxoPredFailure.BadInputsUTxO(_) |
        ConwayUtxoPredFailure.OutsideValidityIntervalUTxO(_, _) |
        ConwayUtxoPredFailure.MaxTxSizeUTxO(_) | ConwayUtxoPredFailure.InputSetEmptyUTxO() |
        ConwayUtxoPredFailure.FeeTooSmallUTxO(_) | ConwayUtxoPredFailure.ValueNotConservedUTxO(_) |
        ConwayUtxoPredFailure.WrongNetwork(_, _) |
        ConwayUtxoPredFailure.WrongNetworkWithdrawal(_, _) |
        ConwayUtxoPredFailure.OutputTooSmallUTxO(_) |
        ConwayUtxoPredFailure.OutputBootAddrAttrsTooBig(_) |
        ConwayUtxoPredFailure.OutputTooBigUTxO(_) |
        ConwayUtxoPredFailure.InsufficientCollateral(_, _) |
        ConwayUtxoPredFailure.ScriptsNotPaidUTxO(_) | ConwayUtxoPredFailure.ExUnitsTooBigUTxO(_) |
        ConwayUtxoPredFailure.CollateralContainsNonADA(_) |
        ConwayUtxoPredFailure.WrongNetworkInTxBody(_) | ConwayUtxoPredFailure.OutsideForecast(_) |
        ConwayUtxoPredFailure.TooManyCollateralInputs(_) |
        ConwayUtxoPredFailure.NoCollateralInputs() |
        ConwayUtxoPredFailure.IncorrectTotalCollateralField(_, _) |
        ConwayUtxoPredFailure.BabbageOutputTooSmallUTxO(_) |
        ConwayUtxoPredFailure.BabbageNonDisjointRefInputs(_) =>
      None

  /** No failure of a sub-transaction holds a script's context: UTXOS of the top level collects the
    * scripts of the batch.
    */
  private def ofDijkstraLedger(f: DijkstraLedgerPredFailure[Dijkstra]): Option[NoVerdict] = f match
    case DijkstraLedgerPredFailure.DijkstraUtxowFailure(e) => ofDijkstraUtxow(e)
    case DijkstraLedgerPredFailure.DijkstraEntitiesFailure(_) |
        DijkstraLedgerPredFailure.DijkstraGovFailure(_) |
        DijkstraLedgerPredFailure.DijkstraTreasuryValueMismatch(_) |
        DijkstraLedgerPredFailure.DijkstraTxRefScriptsSizeTooBig(_) |
        DijkstraLedgerPredFailure.DijkstraSubLedgersFailure(_) =>
      None

  private def ofDijkstraUtxow(f: DijkstraUtxowPredFailure[Dijkstra]): Option[NoVerdict] = f match
    case DijkstraUtxowPredFailure.UtxoFailure(e) => ofDijkstraUtxo(e)
    case DijkstraUtxowPredFailure.InvalidWitnessesUTXOW(_) |
        DijkstraUtxowPredFailure.MissingVKeyWitnessesUTXOW(_) |
        DijkstraUtxowPredFailure.MissingScriptWitnessesUTXOW(_) |
        DijkstraUtxowPredFailure.ScriptWitnessNotValidatingUTXOW(_) |
        DijkstraUtxowPredFailure.MissingTxBodyMetadataHash(_) |
        DijkstraUtxowPredFailure.MissingTxMetadata(_) |
        DijkstraUtxowPredFailure.ConflictingMetadataHash(_) |
        DijkstraUtxowPredFailure.InvalidMetadata() |
        DijkstraUtxowPredFailure.ExtraneousScriptWitnessesUTXOW(_) |
        DijkstraUtxowPredFailure.MissingRedeemers(_) |
        DijkstraUtxowPredFailure.MissingRequiredDatums(_, _) |
        DijkstraUtxowPredFailure.NotAllowedSupplementalDatums(_, _) |
        DijkstraUtxowPredFailure.PPViewHashesDontMatch(_) |
        DijkstraUtxowPredFailure.UnspendableUTxONoDatumHash(_) |
        DijkstraUtxowPredFailure.ExtraRedeemers(_) |
        DijkstraUtxowPredFailure.MalformedScriptWitnesses(_) |
        DijkstraUtxowPredFailure.MalformedReferenceScripts(_) |
        DijkstraUtxowPredFailure.ScriptIntegrityHashMismatch(_, _) |
        DijkstraUtxowPredFailure.MissingRequiredGuards(_) |
        DijkstraUtxowPredFailure.MalformedGuardDatums(_) =>
      None

  private def ofDijkstraUtxo(f: DijkstraUtxoPredFailure[Dijkstra]): Option[NoVerdict] = f match
    case DijkstraUtxoPredFailure.UtxosFailure(e) =>
      e match
        case ConwayUtxosPredFailure.CollectErrors(errors) => collected(errors)(ofDijkstraContext)
        case ConwayUtxosPredFailure.ValidationTagMismatch(_, _) => None
    case DijkstraUtxoPredFailure.BadInputsUTxO(_) |
        DijkstraUtxoPredFailure.OutsideValidityIntervalUTxO(_, _) |
        DijkstraUtxoPredFailure.MaxTxSizeUTxO(_) | DijkstraUtxoPredFailure.InputSetEmptyUTxO() |
        DijkstraUtxoPredFailure.FeeTooSmallUTxO(_) |
        DijkstraUtxoPredFailure.ValueNotConservedUTxO(_) |
        DijkstraUtxoPredFailure.WrongNetwork(_, _) |
        DijkstraUtxoPredFailure.OutputBootAddrAttrsTooBig(_) |
        DijkstraUtxoPredFailure.OutputTooBigUTxO(_) |
        DijkstraUtxoPredFailure.InsufficientCollateral(_, _) |
        DijkstraUtxoPredFailure.ScriptsNotPaidUTxO(_) |
        DijkstraUtxoPredFailure.ExUnitsTooBigUTxO(_) |
        DijkstraUtxoPredFailure.CollateralContainsNonADA(_) |
        DijkstraUtxoPredFailure.WrongNetworkInTxBody(_) |
        DijkstraUtxoPredFailure.OutsideForecast(_) |
        DijkstraUtxoPredFailure.TooManyCollateralInputs(_) |
        DijkstraUtxoPredFailure.NoCollateralInputs() |
        DijkstraUtxoPredFailure.IncorrectTotalCollateralField(_, _) |
        DijkstraUtxoPredFailure.BabbageOutputTooSmallUTxO(_) |
        DijkstraUtxoPredFailure.BabbageNonDisjointRefInputs(_) |
        DijkstraUtxoPredFailure.PtrPresentInCollateralReturn(_) |
        DijkstraUtxoPredFailure.ValueNotConservedInLegacyMode(_) =>
      None

  /** Dijkstra's own errors of a script's context are the reference's; that of a sub-transaction's
    * script holds another.
    */
  @tailrec private def ofDijkstraContext(e: DijkstraContextError[Dijkstra]): Option[NoVerdict] =
    e match
      case DijkstraContextError.ConwayContextError(error) =>
        inConwayContext(error)(inBabbageContext(_)(ofDijkstrasAlonzoContext))
      case DijkstraContextError.SubTxContextError(_, error) => ofDijkstraContext(error)
      case DijkstraContextError.PointerPresentInOutput(_) |
          DijkstraContextError.UnsupportedScriptInSubTx(_, _) |
          DijkstraContextError.DirectDepositsNotSupported(_) |
          DijkstraContextError.AccountBalanceIntervalsNotSupported(_) |
          DijkstraContextError.StartingAccountBalanceIntervalsNotSupported(_) |
          DijkstraContextError.GuardScriptHashesNotSupported(_) |
          DijkstraContextError.RequiredTopLevelGuardsNotSupported(_) |
          DijkstraContextError.ScriptHashNotFoundForPurpose(_) =>
        None

  /** Alonzo's errors of a context as Dijkstra's rules make them: unlike in the eras
    * [[TranslationOrigin.ofAlonzo]] tells them apart for, an unsupported certificate or purpose and
    * an impossible context are the reference's own (`Dijkstra/TxInfo.hs:369-383` and
    * `Alonzo/Plutus/TxInfo.hs:222-229`, cardano-ledger 8261c3ff).
    */
  private def ofDijkstrasAlonzoContext(e: AlonzoContextError[Dijkstra]): Option[NoVerdict] = e match
    case AlonzoContextError.CertificateNotSupported(_) |
        AlonzoContextError.PlutusPurposeNotSupported(_) |
        AlonzoContextError.ImpossibleContextError(_) =>
      None
    case AlonzoContextError.TranslationLogicMissingInput(_) |
        AlonzoContextError.TimeTranslationPastHorizon(_) | AlonzoContextError.Undecodable(_, _) =>
      ofAlonzoContext(e)

  /** Conway's own errors of a script's context are the reference's. */
  private def ofConwayContext(e: ConwayContextError[Conway]): Option[NoVerdict] =
    inConwayContext(e)(ofBabbageContext)

  private def inConwayContext[E <: EraTag](e: ConwayContextError[E])(
      babbage: BabbageContextError[E] => Option[NoVerdict]
  ): Option[NoVerdict] = e match
    case ConwayContextError.BabbageContextError(error) => babbage(error)
    case ConwayContextError.CertificateNotSupported(_) |
        ConwayContextError.PlutusPurposeNotSupported(_) |
        ConwayContextError.CurrentTreasuryFieldNotSupported(_) |
        ConwayContextError.VotingProceduresFieldNotSupported(_) |
        ConwayContextError.ProposalProceduresFieldNotSupported(_) |
        ConwayContextError.TreasuryDonationFieldNotSupported(_) |
        ConwayContextError.ReferenceInputsNotDisjointFromInputs(_) =>
      None

  /** Babbage's own errors of a script's context are the reference's. */
  private def ofBabbageContext[E <: EraTag](e: BabbageContextError[E]): Option[NoVerdict] =
    inBabbageContext(e)(ofAlonzoContext)

  private def inBabbageContext[E <: EraTag](e: BabbageContextError[E])(
      alonzo: AlonzoContextError[E] => Option[NoVerdict]
  ): Option[NoVerdict] = e match
    case BabbageContextError.AlonzoContextError(error) => alonzo(error)
    case BabbageContextError.ByronTxOutInContext(_) |
        BabbageContextError.RedeemerPointerPointsToNothing(_) |
        BabbageContextError.InlineDatumsNotSupported(_) |
        BabbageContextError.ReferenceScriptsNotSupported(_) |
        BabbageContextError.ReferenceInputsNotSupported(_) =>
      None

  /** Alonzo's errors of a script's context, told apart by [[TranslationOrigin]]: the reference's, a
    * context without the times of slots, or a defect of this build.
    */
  def ofAlonzoContext[E <: EraTag](e: AlonzoContextError[E]): Option[NoVerdict] =
    TranslationOrigin.ofAlonzo(e) match
      case TranslationOrigin.Reference => None
      case TranslationOrigin.Node =>
        Some(
          incomplete(e).fold[NoVerdict](NoVerdict.Defect(RuleDefect.ScriptContext(e)))(
            NoVerdict.Incomplete(_)
          )
        )

  private def incomplete[E <: EraTag](e: AlonzoContextError[E]): Option[IncompleteContext] =
    e match
      case AlonzoContextError.TimeTranslationPastHorizon(TranslationError.NoEraHistory) =>
        Some(IncompleteContext.NoEraHistory)
      case AlonzoContextError.TimeTranslationPastHorizon(TranslationError.NoClockSample(slot)) =>
        Some(IncompleteContext.NoClockSample(slot))
      case AlonzoContextError.TimeTranslationPastHorizon(_) |
          AlonzoContextError.TranslationLogicMissingInput(_) |
          AlonzoContextError.CertificateNotSupported(_) |
          AlonzoContextError.PlutusPurposeNotSupported(_) | AlonzoContextError.Undecodable(_, _) |
          AlonzoContextError.ImpossibleContextError(_) =>
        None
