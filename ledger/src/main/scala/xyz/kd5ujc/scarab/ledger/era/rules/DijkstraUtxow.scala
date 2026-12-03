// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.rules

import cats.{Id, Monad}
import cats.data.{Chain, NonEmptyList, NonEmptySet}
import cats.mtl.{Raise, Stateful, Tell}
import cats.syntax.all.*
import scala.collection.immutable.SortedSet
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.{LedgerDefect, TxIn, Verdicts}
import xyz.kd5ujc.scarab.ledger.era.*
import xyz.kd5ujc.scarab.ledger.era.Relation.*
import xyz.kd5ujc.scarab.ledger.era.conway.ConwayUTxO
import xyz.kd5ujc.scarab.ledger.era.dijkstra.{DijkstraUTxO, PlutusLegacyMode}
import xyz.kd5ujc.scarab.ledger.rules.{Judge, Sts, Test}
import xyz.kd5ujc.scarab.ledger.state.{
  Credential,
  Dijkstra,
  EraTag,
  Guard,
  PState,
  StakePoolParams,
  UTxOState
}
import xyz.kd5ujc.scarab.plutus.{ScriptDecoder, ScriptEvaluator}

// UTXOW of Dijkstra as the reference writes it (cardano-ledger 9df9f98c,
// `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Utxow.hs`): its failures, the guards'
// checks and its transition, which runs the predicates of Shelley's, Alonzo's and Babbage's UTXOW
// (`Utxow.scala`) over every level of the batch where the reference aggregates them, and embeds
// Dijkstra's UTXO ([[DijkstraUtxo]]). Its injections of the earlier eras' failures are total: the
// one the reference calls impossible in Conway (the MIR quorum's) has no value at Dijkstra either
// ([[MirSigners]]).

/** `data DijkstraUtxowPredFailure era` (`Dijkstra/Rules/Utxow.hs:93-143`, cardano-ledger 9df9f98c),
  * its constructors in the reference's order, which is their tag (`:381-401`).
  */
enum DijkstraUtxowPredFailure[E <: EraTag]:
  case UtxoFailure(failure: UtxoPredFailure[E])

  /** The keys of the key and bootstrap witnesses whose signature does not verify. */
  case InvalidWitnessesUTXOW(keys: NonEmptyList[Bytes])
  case MissingVKeyWitnessesUTXOW(hashes: NonEmptySet[Bytes])
  case MissingScriptWitnessesUTXOW(hashes: NonEmptySet[Bytes])
  case ScriptWitnessNotValidatingUTXOW(hashes: NonEmptySet[Bytes])
  case MissingTxBodyMetadataHash(hash: Bytes)
  case MissingTxMetadata(hash: Bytes)
  case ConflictingMetadataHash(mismatch: Mismatch[RelEQ, Bytes])
  case InvalidMetadata()
  case ExtraneousScriptWitnessesUTXOW(hashes: NonEmptySet[Bytes])

  /** The purposes with no redeemer, as items, with the hash of the script each needs. */
  case MissingRedeemers(purposes: NonEmptyList[(PlutusPurpose[AsItem, E], Bytes)])

  /** The datums missing, and the witnesses' datums. */
  case MissingRequiredDatums(missing: NonEmptySet[Bytes], received: Set[Bytes])

  /** The supplemental datums not allowed, and those allowed. */
  case NotAllowedSupplementalDatums(unallowed: NonEmptySet[Bytes], acceptable: Set[Bytes])
  case PPViewHashesDontMatch(mismatch: Mismatch[RelEQ, Option[Bytes]])
  case UnspendableUTxONoDatumHash(inputs: NonEmptySet[TxIn])
  case ExtraRedeemers(purposes: NonEmptyList[PlutusPurpose[AsIx, E]])
  case MalformedScriptWitnesses(hashes: NonEmptySet[Bytes])
  case MalformedReferenceScripts(hashes: NonEmptySet[Bytes])

  /** The supplied and computed hashes, and the bytes the computed one is over. */
  case ScriptIntegrityHashMismatch(
      mismatch: Mismatch[RelEQ, Option[Bytes]],
      expected: Option[Bytes]
  )

  /** The guards the levels require of the top level that its guards lack. */
  case MissingRequiredGuards(credentials: NonEmptySet[Credential[Guard]])

  /** The required guards whose datum is present where it must not be, or absent where it must be.
    */
  case MalformedGuardDatums(credentials: NonEmptySet[Credential[Guard]])

object DijkstraUtxowPredFailure:
  given [E <: EraTag]: CanEqual[DijkstraUtxowPredFailure[E], DijkstraUtxowPredFailure[E]] =
    CanEqual.derived

/** Dijkstra's functions of UTXOW (`eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Utxow.hs`,
  * cardano-ledger 9df9f98c).
  */
object DijkstraUtxow:
  /** The order of a set of guards: the reference's derived `Ord` of a credential. */
  private val guardOrdering: Ordering[Credential[Guard]] =
    cats.Order[Credential[Guard]].toOrdering

  /** `conwayToDijkstraUtxowPredFailure` (`Dijkstra/Rules/Utxow.hs:436-459`, cardano-ledger
    * 9df9f98c): each failure as Dijkstra's own.
    */
  def conwayToDijkstraUtxowPredFailure[E <: EraTag](
      failure: ConwayUtxowPredFailure[E]
  ): DijkstraUtxowPredFailure[E] = failure match
    case ConwayUtxowPredFailure.UtxoFailure(f) => DijkstraUtxowPredFailure.UtxoFailure(f)
    case ConwayUtxowPredFailure.InvalidWitnessesUTXOW(ks) =>
      DijkstraUtxowPredFailure.InvalidWitnessesUTXOW(ks)
    case ConwayUtxowPredFailure.MissingVKeyWitnessesUTXOW(ks) =>
      DijkstraUtxowPredFailure.MissingVKeyWitnessesUTXOW(ks)
    case ConwayUtxowPredFailure.MissingScriptWitnessesUTXOW(hs) =>
      DijkstraUtxowPredFailure.MissingScriptWitnessesUTXOW(hs)
    case ConwayUtxowPredFailure.ScriptWitnessNotValidatingUTXOW(hs) =>
      DijkstraUtxowPredFailure.ScriptWitnessNotValidatingUTXOW(hs)
    case ConwayUtxowPredFailure.MissingTxBodyMetadataHash(dh) =>
      DijkstraUtxowPredFailure.MissingTxBodyMetadataHash(dh)
    case ConwayUtxowPredFailure.MissingTxMetadata(dh) =>
      DijkstraUtxowPredFailure.MissingTxMetadata(dh)
    case ConwayUtxowPredFailure.ConflictingMetadataHash(mm) =>
      DijkstraUtxowPredFailure.ConflictingMetadataHash(mm)
    case ConwayUtxowPredFailure.InvalidMetadata() => DijkstraUtxowPredFailure.InvalidMetadata()
    case ConwayUtxowPredFailure.ExtraneousScriptWitnessesUTXOW(hs) =>
      DijkstraUtxowPredFailure.ExtraneousScriptWitnessesUTXOW(hs)
    case ConwayUtxowPredFailure.MissingRedeemers(pps) =>
      DijkstraUtxowPredFailure.MissingRedeemers(pps)
    case ConwayUtxowPredFailure.MissingRequiredDatums(hs1, hs2) =>
      DijkstraUtxowPredFailure.MissingRequiredDatums(hs1, hs2)
    case ConwayUtxowPredFailure.NotAllowedSupplementalDatums(hs1, hs2) =>
      DijkstraUtxowPredFailure.NotAllowedSupplementalDatums(hs1, hs2)
    case ConwayUtxowPredFailure.PPViewHashesDontMatch(mm) =>
      DijkstraUtxowPredFailure.PPViewHashesDontMatch(mm)
    case ConwayUtxowPredFailure.UnspendableUTxONoDatumHash(txs) =>
      DijkstraUtxowPredFailure.UnspendableUTxONoDatumHash(txs)
    case ConwayUtxowPredFailure.ExtraRedeemers(pps) => DijkstraUtxowPredFailure.ExtraRedeemers(pps)
    case ConwayUtxowPredFailure.MalformedScriptWitnesses(hs) =>
      DijkstraUtxowPredFailure.MalformedScriptWitnesses(hs)
    case ConwayUtxowPredFailure.MalformedReferenceScripts(hs) =>
      DijkstraUtxowPredFailure.MalformedReferenceScripts(hs)
    case ConwayUtxowPredFailure.ScriptIntegrityHashMismatch(mm, f) =>
      DijkstraUtxowPredFailure.ScriptIntegrityHashMismatch(mm, f)

  /** `validateGuardDatums` (`Dijkstra/Rules/Utxow.hs:465-495`, cardano-ledger 9df9f98c): the
    * required top-level guards of a body of either level whose datum disagrees with the kind of
    * their credential: a key's or a native script's must have none, a Plutus script's must have
    * one; a script the transaction does not provide is not judged. SUBUTXOW runs it on a
    * sub-transaction's body.
    */
  def validateGuardDatums[E <: EraTag, L <: TxLevel](
      scriptsProvided: ScriptsProvided[E],
      txBody: TxBody[L, E]
  )(using
      b: DijkstraEraTxBody[E],
      l: b.Level[L],
      s: EraScript[E]
  ): Test[DijkstraUtxowPredFailure.MalformedGuardDatums[E]] =
    val malformed = b.requiredTopLevelGuards[L](txBody).collect {
      case (cred @ Credential.KeyHashObj(_), Some(_)) => cred
      case (cred @ Credential.ScriptHashObj(scriptHash), mbDatum)
          if scriptsProvided.unScriptsProvided
            .get(scriptHash.bytes)
            .exists(script => EraScript.isNativeScript[E](script) == mbDatum.isDefined) =>
        cred
    }
    Test.failureOnJust(NonEmptySet.fromSet(SortedSet.from(malformed)(using guardOrdering)))(
      new DijkstraUtxowPredFailure.MalformedGuardDatums[E](_)
    )

  private val t = EraTx.dijkstra
  private val b = EraTxBody.dijkstra
  private val u = EraUTxO.dijkstra
  private given BothLevels[TxLevel.Top] = BothLevels.Top

  /** `validateDijkstraNeededWitnesses` (`Dijkstra/Rules/Utxow.hs:510-527`, cardano-ledger 2db03976,
    * 7ec62bae0): Shelley's `validateNeededWitnesses`, but the owners of a pool the body registers
    * are needed only where `poolOwnersWitnessRequired` holds of the pool state `pState`
    * ([[DijkstraUTxO.poolOwnersWitnessRequired]]), and never for a phase-2 invalid transaction.
    * UTXOW gives it the transaction's own flag and the pool state after its sub-transactions;
    * SUBUTXOW the top-level transaction's flag and the certificate state it starts from.
    */
  def validateDijkstraNeededWitnesses[L <: TxLevel](
      isPhase2Valid: IsPhase2Valid,
      witsKeyHashes: Set[Bytes],
      pState: PState,
      utxo: UTxO[Dijkstra],
      txBody: TxBody[L, Dijkstra]
  )(using l: BothLevels[L]): Test[ShelleyUtxowPredFailure.MissingVKeyWitnessesUTXOW[Dijkstra]] =
    val ownersWitnessRequired: StakePoolParams => Boolean = isPhase2Valid match
      case IsPhase2Valid.Phase2Valid   => DijkstraUTxO.poolOwnersWitnessRequired(pState)
      case IsPhase2Valid.Phase2Invalid => _ => false
    val needed =
      ConwayUTxO.getConwayWitsVKeyNeededWith[Dijkstra, L](ownersWitnessRequired)(utxo, txBody)(using
        b,
        l
      )
    Test.failureOnJust(NonEmptySet.fromSet(SortedSet.from(needed -- witsKeyHashes)))(
      new ShelleyUtxowPredFailure.MissingVKeyWitnessesUTXOW[Dijkstra](_)
    )

  /** The guards the levels of the batch require of the top level (`requiredTopLevelGuards`, of the
    * top level and of each sub-transaction) that its guards lack
    * (`Dijkstra/Rules/Utxow.hs:312-318`, cardano-ledger 9df9f98c).
    */
  def validateRequiredGuards(
      txBody: TxBody[TxLevel.Top, Dijkstra]
  ): Test[DijkstraUtxowPredFailure.MissingRequiredGuards[Dijkstra]] =
    val requiredGuards = b.requiredTopLevelGuards[TxLevel.Top](txBody).keySet ++ b
      .subTransactions(txBody)
      .toVector
      .flatMap(sub => b.requiredTopLevelGuards[TxLevel.Sub](sub.body)(using BothLevels.Sub).keySet)
    val topLevelGuards = b.guards[TxLevel.Top](txBody).toVector.toSet
    Test.failureOnJust(
      NonEmptySet.fromSet(
        SortedSet.from(requiredGuards -- topLevelGuards)(using guardOrdering)
      )
    )(
      new DijkstraUtxowPredFailure.MissingRequiredGuards[Dijkstra](_)
    )

  /** `dijkstraUtxowTransition` (`Dijkstra/Rules/Utxow.hs:216-325`, cardano-ledger 9df9f98c), every
    * lookup against the UTxO set before the transaction (`ueOriginalUtxo`), every failure recorded
    * in the reference's order and injected into Dijkstra's:
    *   - the failing needed native scripts of the top level, among the scripts the whole batch
    *     provides;
    *   - the missing and extraneous scripts across every level: the scripts every level needs less
    *     the reference scripts of every level's inputs and reference inputs, against every level's
    *     witnesses;
    *   - the datums of the top level's inputs, the supplemental datums allowed those of the body
    *     without its sub-transactions in the legacy mode;
    *   - the top level's redeemers;
    *   - the signatures (on the signal), the keys needed ([[validateDijkstraNeededWitnesses]], the
    *     pool state after the sub-transactions, commit 7ec62bae0), the auxiliary data and the
    *     well-formed scripts (on the signal), and the script integrity hash, of the top level;
    *   - the guards the levels require of the top level (on the signal), and the required guards'
    *     datums;
    * then Dijkstra's UTXO as a sub-rule, its failures and events embedded in UTXOW's
    * ([[EmbedUtxoInUtxow]]). A signature check or a script decoding with no verdict is raised as
    * the node's `LedgerDefect`, as in Babbage's ([[BabbageUtxow.babbageUtxowTransition]]); UTXO
    * raises its own.
    */
  def dijkstraUtxowTransition[F[_]: Monad](
      env: DijkstraUtxoEnv[Dijkstra],
      stAnnTx: StAnnTx[TxLevel.Top, Dijkstra],
      context: DijkstraUtxoContext,
      verdicts: Verdicts,
      decoder: ScriptDecoder[Id]
  )(using
      state: Stateful[F, UTxOState[Dijkstra]],
      judge: Judge[F, UtxowPredFailure[Dijkstra]],
      events: Tell[F, Chain[UtxowEvent[Dijkstra]]],
      evaluator: ScriptEvaluator[F],
      unavailable: Raise[F, ScriptVerdictUnavailable],
      stateDefect: Raise[F, UtxoStateDefect],
      defect: Raise[F, LedgerDefect],
      deferral: Phase2Deferral[F, Dijkstra]
  ): F[Unit] =
    val embedUtxo = EmbedUtxoInUtxow.dijkstra
    val pp = env.pp
    val originalUtxo = env.originalUtxo
    val tx = t.txStAnnTx[TxLevel.Top](stAnnTx)
    val txBody = t.body[TxLevel.Top](tx)
    val wits = t.wits[TxLevel.Top](tx)
    lazy val subTxs = b.subTransactions(txBody).toVector
    lazy val scriptsProvided = u.scriptsProvidedStAnnTx[TxLevel.Top](stAnnTx)
    lazy val witsKeyHashes = EraTxWits.keyHashWitnessesTxWits[Dijkstra](wits)(using t.witsOf)
    lazy val topScriptsNeeded = u.scriptsNeededStAnnTx[TxLevel.Top](stAnnTx)
    lazy val topScriptHashesNeeded = u.getScriptsHashesNeeded(topScriptsNeeded)
    lazy val allScriptHashesNeeded = topScriptHashesNeeded ++ u
      .subTransactionsStAnnTx(stAnnTx)
      .flatMap(sub => u.scriptsHashesNeededStAnnTx[TxLevel.Sub](sub)(using SubOnly.Sub))
    lazy val witnessScripts = t.witsOf.scriptTxWits(wits).keySet ++ subTxs.flatMap(sub =>
      t.witsOf.scriptTxWits(t.wits[TxLevel.Sub](sub)(using BothLevels.Sub)).keySet
    )
    lazy val allRefScriptInputs =
      b.referenceInputs[TxLevel.Top](txBody) ++ b.inputs[TxLevel.Top](txBody) ++ subTxs.flatMap {
        sub =>
          b.referenceInputs[TxLevel.Sub](sub.body)(using BothLevels.Sub) ++
            b.inputs[TxLevel.Sub](sub.body)(using BothLevels.Sub)
      }
    // the reference scripts of the outputs the batch creates count too (CIP-0172, commit
    // 8ad70261c; `Utxow.hs:270-289`, cardano-ledger 2db03976), the earlier kept by `<>`
    lazy val refScripts =
      (BabbageUTxO.getReferenceScripts(originalUtxo, allRefScriptInputs)(using b.outputsOf) ++
        DijkstraUTxO.getRefScriptsFromCreatedTxOuts(txBody)).keySet
    lazy val datums = u.plutusLegacyModeStAnnTx(stAnnTx) match
      case PlutusLegacyMode.Legacy =>
        AlonzoUtxow.missingRequiredDatumsAllowing[Dijkstra, TxLevel.Top](
          scriptsProvided,
          originalUtxo,
          tx,
          DijkstraUTxO.getDijkstraSupplementalDataHashesWithoutSubTransactions(originalUtxo, txBody)
        )
      case PlutusLegacyMode.NotLegacy =>
        AlonzoUtxow.missingRequiredDatums[Dijkstra, TxLevel.Top](scriptsProvided, originalUtxo, tx)
    // every predicate's condition is evaluated only when the judgment checks predicates
    // (`ValidateNone`, [[Sts.validating]]), so the values above are lazy
    def test[A](t: => Test[A])(using inject: InjectUtxowFailure[A, Dijkstra]): F[Unit] =
      Sts.runTest[F, UtxowPredFailure[Dijkstra]](t.leftMap(_.map(inject.injectFailure)))
    def checked[A](t: => Either[LedgerDefect, Test[A]])(using
        InjectUtxowFailure[A, Dijkstra]
    ): F[Unit] =
      Sts.validating[F, UtxowPredFailure[Dijkstra]](
        Sts.lift[F, LedgerDefect, Test[A]](t).flatMap(test(_))
      )
    def onSignal(fa: => F[Unit]): F[Unit] = context.validation match
      case xyz.kd5ujc.scarab.ledger.TxEnv.Validation.All       => fa
      case xyz.kd5ujc.scarab.ledger.TxEnv.Validation.NonStatic => Monad[F].unit
    given Judge[F, UtxoPredFailure[Dijkstra]] = judge.contramap(embedUtxo.wrapFailed)
    given Tell[F, Chain[AlonzoUtxoEvent[Dijkstra]]] = new Tell[F, Chain[AlonzoUtxoEvent[Dijkstra]]]:
      val functor: cats.Functor[F] = events.functor
      def tell(l: Chain[AlonzoUtxoEvent[Dijkstra]]): F[Unit] =
        events.tell(l.map(embedUtxo.wrapEvent))
    for
      _ <- test(
        BabbageUtxow.validateFailedBabbageScripts[Dijkstra, TxLevel.Top](
          tx,
          scriptsProvided,
          topScriptHashesNeeded
        )
      )
      _ <- test(
        BabbageUtxow.babbageMissingScripts[Dijkstra](
          pp,
          allScriptHashesNeeded,
          refScripts,
          witnessScripts
        )
      )
      _ <- test(datums)
      _ <- test(
        AlonzoUtxow.hasExactSetOfRedeemers[Dijkstra, TxLevel.Top](
          tx,
          scriptsProvided,
          topScriptsNeeded
        )
      )
      _ <- onSignal(checked(ShelleyUtxow.validateVerifiedWits[Dijkstra, TxLevel.Top](tx, verdicts)))
      // `validateDijkstraNeededWitnesses isPhase2Valid witsKeyHashes pState originalUtxo txBody`
      // (`Dijkstra/Rules/Utxow.hs:309-310`, cardano-ledger 2db03976)
      _ <- test(
        validateDijkstraNeededWitnesses[TxLevel.Top](
          t.isValid(tx),
          witsKeyHashes,
          env.pState,
          originalUtxo,
          txBody
        )
      )
      _ <- onSignal(
        checked(ShelleyUtxow.validateMetadata[Dijkstra, TxLevel.Top](decoder, pp, stAnnTx))
      )
      _ <- onSignal(checked(BabbageUtxow.validateScriptsWellFormed[Dijkstra](decoder, pp, stAnnTx)))
      _ <- test(
        AlonzoUtxow.checkScriptIntegrityHash[Dijkstra, TxLevel.Top](
          tx,
          pp,
          ScriptIntegrity.mkScriptIntegrity[Dijkstra, TxLevel.Top](
            pp,
            tx,
            u.plutusLanguagesUsedStAnnTx[TxLevel.Top](stAnnTx)
          )
        )
      )
      _ <- onSignal(test(validateRequiredGuards(txBody)))
      _ <- test(validateGuardDatums[Dijkstra, TxLevel.Top](scriptsProvided, txBody))
      _ <- judge.nest(DijkstraUtxo.dijkstraUtxoTransition[F](env, stAnnTx, context))
    yield ()
