// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.rules

import scala.collection.immutable.{ListMap, SortedSet}
import cats.{Id, Monad}
import cats.data.{Chain, NonEmptyList, NonEmptySet}
import cats.mtl.{Ask, Raise, Stateful, Tell}
import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.{
  GenDelegPair,
  LedgerDefect,
  LedgerFailure,
  ScriptLocation,
  TxIn,
  Verdicts,
  WitnessCheck
}
import xyz.kd5ujc.scarab.plutus.{EvalFailure, ScriptDecoder}
import xyz.kd5ujc.scarab.ledger.era.*
import xyz.kd5ujc.scarab.ledger.era.Relation.*
import xyz.kd5ujc.scarab.ledger.rules.{Globals, Judge, Sts, Test}
import xyz.kd5ujc.scarab.ledger.state.{
  Allegra,
  Alonzo,
  Babbage,
  CertState,
  EraTag,
  Genesis,
  KeyHash,
  Mary,
  Shelley,
  UTxOState,
  Word64
}

// The predicates of UTXOW as the reference writes them, each generic in its era and asking for the
// reference's classes (cardano-ledger f649f975, the `Rules/Utxow.hs` of each era), and the UTXOW
// transitions of Shelley (which Allegra and Mary run), Alonzo, Babbage and Conway, each of which
// embeds the era's UTXO, as
// `era/rules/Utxo.scala` writes UTXO's. A predicate reports the failure type of its era
// (`UtxowFailures.scala`), and the rule injects it into its own.

/** A non-empty set of hashes, if there are any. */
private def hashes(hs: Set[Bytes]): Option[NonEmptySet[Bytes]] =
  NonEmptySet.fromSet(SortedSet.from(hs))

/** The defect of a script the decoder gives no verdict for, in the transaction `txId`, as the flat
  * checks report it.
  */
private[rules] def unavailable(txId: Bytes)(u: UnavailableScript): LedgerDefect =
  LedgerFailure.Unavailable(
    txId,
    ScriptLocation.Phase1(u.scriptHash),
    EvalFailure.Unsupported(u.cause)
  )

/** Shelley's predicates of UTXOW (`eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Utxow.hs`,
  * cardano-ledger f649f975).
  */
object ShelleyUtxow:
  /** `validateVerifiedWits` (`Shelley/Rules/Utxow.hs:390-407`, cardano-ledger f649f975): the keys
    * of the key witnesses, then of the bootstrap witnesses, whose signature of the body's hash does
    * not verify. The key witnesses are in their set's order (`Ord WitVKey`), as the reference lists
    * them; the bootstrap witnesses in the order `bootAddrTxWits` gives, a sequence the decoder
    * holds in the reference's set order (`Ord BootstrapWitness`, by address root, one per root:
    * [[xyz.kd5ujc.scarab.ledger.BootstrapWitness.set]]). The node's signature checks are
    * `verdicts`; one that gives no verdict is a defect of the provider, not a failure of the
    * transaction (`LedgerFailure.Unverifiable`), as in the removed flat check.
    */
  def validateVerifiedWits[E <: EraTag, L <: TxLevel](tx: Tx[L, E], verdicts: Verdicts)(using
      t: EraTx[E],
      l: t.bodyOf.Level[L]
  ): Either[LedgerDefect, Test[ShelleyUtxowPredFailure.InvalidWitnessesUTXOW[E]]] =
    val txBodyHash = t.bodyOf.id[L](t.body[L](tx))
    verifiedWitsAsked[E, L](tx)
      .traverseFilter(asked =>
        verdicts
          .witness(asked.vkey, asked.signature, asked.message)
          .map(valid => Option.unless(valid)(asked.vkey))
      )
      .bimap(
        LedgerFailure.Unverifiable(txBodyHash, _),
        failed =>
          Test.failureOnJust(NonEmptyList.fromList(failed.toList))(
            new ShelleyUtxowPredFailure.InvalidWitnessesUTXOW[E](_)
          )
      )

  /** The signature checks [[validateVerifiedWits]] asks `verdicts` for, in its order: each key
    * witness, then each bootstrap witness, of the body's hash. A node that verifies them ahead of
    * the rules (`VerificationCache`) verifies exactly these, so what it remembers is what the rule
    * asks.
    */
  def verifiedWitsAsked[E <: EraTag, L <: TxLevel](tx: Tx[L, E])(using
      t: EraTx[E],
      l: t.bodyOf.Level[L]
  ): Vector[WitnessCheck] =
    val txBodyHash = t.bodyOf.id[L](t.body[L](tx))
    val wits = t.wits[L](tx)
    (t.witsOf.addrTxWits(wits).toVector.map(w => (w.vkey, w.signature)) ++
      t.witsOf.bootAddrTxWits(wits).map(w => (w.vkey, w.signature)))
      .map((vkey, signature) => WitnessCheck(vkey, signature, txBodyHash))

  /** `validateNeededWitnesses` (`Shelley/Rules/Utxow.hs:409-423`, cardano-ledger f649f975): the
    * hashes of the keys that must sign (`getWitsVKeyNeeded`) and that no witness provides.
    */
  def validateNeededWitnesses[E <: EraTag, L <: TxLevel](
      witsKeyHashes: Set[Bytes],
      certState: xyz.kd5ujc.scarab.ledger.state.CertState[E],
      utxo: UTxO[E],
      txBody: TxBody[L, E]
  )(using
      u: EraUTxO[E],
      l: u.txOf.bodyOf.Level[L]
  ): Test[ShelleyUtxowPredFailure.MissingVKeyWitnessesUTXOW[E]] =
    val needed = u.getWitsVKeyNeeded[L](certState, utxo, txBody)
    Test.failureOnJust(hashes(needed -- witsKeyHashes))(
      new ShelleyUtxowPredFailure.MissingVKeyWitnessesUTXOW[E](_)
    )

  /** `validateFailedNativeScripts` (`Shelley/Rules/Utxow.hs:366-373`, cardano-ledger f649f975;
    * `:377-384` at 9df9f98c): every native script provided that does not hold
    * (`validateNativeScript`), needed or not, by its hash. Alonzo runs it
    * ([[AlonzoUtxow.alonzoStyleWitness]]); Babbage checks the needed ones alone
    * ([[BabbageUtxow.validateFailedBabbageScripts]]).
    */
  def validateFailedNativeScripts[E <: EraTag, L <: TxLevel](
      scriptsProvided: ScriptsProvided[E],
      tx: Tx[L, E]
  )(using
      t: EraTx[E],
      l: t.bodyOf.Level[L]
  ): Test[ShelleyUtxowPredFailure.ScriptWitnessNotValidatingUTXOW[E]] =
    val s = t.witsOf.scriptsOf
    val failedScripts = scriptsProvided.unScriptsProvided.filter((_, script) =>
      s.getNativeScript(script).exists(native => !t.validateNativeScript[L](tx, native))
    )
    Test.failureOnJust(hashes(failedScripts.keySet))(
      new ShelleyUtxowPredFailure.ScriptWitnessNotValidatingUTXOW[E](_)
    )

  /** The failures [[validateMissingScripts]] reports. */
  type ScriptsFailure[E <: EraTag] = ShelleyUtxowPredFailure.MissingScriptWitnessesUTXOW[E] |
    ShelleyUtxowPredFailure.ExtraneousScriptWitnessesUTXOW[E]

  /** `validateMissingScripts` (`Shelley/Rules/Utxow.hs:378-388`, cardano-ledger f649f975;
    * `:389-399` at 9df9f98c): the scripts provided are exactly those needed, `sNeeded` the hashes
    * of Shelley's form of the scripts needed (`ShelleyScriptsNeeded`). The needed ones not provided
    * first, then the provided ones not needed.
    */
  def validateMissingScripts[E <: EraTag](
      sNeeded: Set[Bytes],
      scriptsProvided: ScriptsProvided[E]
  ): Test[ScriptsFailure[E]] =
    val sProvided = scriptsProvided.unScriptsProvided.keySet
    Test.all[ScriptsFailure[E]](
      Test.failureOnJust(hashes(sNeeded -- sProvided))(
        new ShelleyUtxowPredFailure.MissingScriptWitnessesUTXOW[E](_)
      ),
      Test.failureOnJust(hashes(sProvided -- sNeeded))(
        new ShelleyUtxowPredFailure.ExtraneousScriptWitnessesUTXOW[E](_)
      )
    )

  /** `validateMIRInsufficientGenesisSigs` (`Shelley/Rules/Utxow.hs:449-471`, cardano-ledger
    * f649f975; `:460-482` at 9df9f98c): a transaction with a certificate that moves instantaneous
    * rewards (`isInstantaneousRewards`, `getMirTxCert`, `Shelley/TxCert.hs:564-565`) is signed by
    * at least `coreNodeQuorum` of the genesis delegates, the hashes of the delegates' keys (the
    * values of the genesis delegations, `genDelegKeyHash`). The refusal names those that signed
    * (`genSig`), possibly none. The quorum is `Globals` ' (`quorum`), a `Word64`, and the count is
    * compared as an `Int` with the quorum narrowed to one (`Set.size genSig >= fromIntegral
    * coreNodeQuorum`, `:470`), which wraps a quorum from 2^63 up to a negative `Int` that every
    * count reaches ([[Word64.haskellInt]]).
    */
  def validateMIRInsufficientGenesisSigs[E <: EraTag](
      genDelegs: Map[KeyHash[Genesis], GenDelegPair],
      coreNodeQuorum: Word64,
      witsKeyHashes: Set[Bytes],
      tx: Tx[TxLevel.Top, E]
  )(using
      t: EraTx[E],
      c: ShelleyEraTxCertToBabbage[E],
      signers: Set[Bytes] =:= MirSigners[E]
  ): Test[ShelleyUtxowPredFailure.MIRInsufficientGenesisSigsUTXOW[E]] =
    val genDelegates = genDelegs.values.map(_.delegate).toSet
    val genSig = genDelegates.intersect(witsKeyHashes)
    val txBody = t.body[TxLevel.Top](tx)(using t.bodyOf.top)
    val mirCerts =
      t.bodyOf.certs[TxLevel.Top](txBody)(using t.bodyOf.top).filter(c.getMirTxCert(_).isDefined)
    Test.failureUnless(
      mirCerts.isEmpty || genSig.size.toLong >= coreNodeQuorum.haskellInt,
      new ShelleyUtxowPredFailure.MIRInsufficientGenesisSigsUTXOW[E](signers(genSig))
    )

  /** The failures [[validateMetadata]] reports, the domain of an injection it asks for. */
  type MetadataFailure[E <: EraTag] = ShelleyUtxowPredFailure.MissingTxBodyMetadataHash[E] |
    ShelleyUtxowPredFailure.MissingTxMetadata[E] |
    ShelleyUtxowPredFailure.ConflictingMetadataHash[E] | ShelleyUtxowPredFailure.InvalidMetadata[E]

  /** `validateMetadata` (`Shelley/Rules/Utxow.hs:427-443`, cardano-ledger f649f975): the body's
    * hash of the auxiliary data and the data go together, and with both the hash is the data's
    * (`ConflictingMetadataHash`) and the data well formed at the parameters' protocol version
    * (`InvalidMetadata`, `validateTxAuxData` with the annotated transaction's cache), both
    * reported. A script the decoder gives no verdict for is a defect of this implementation
    * ([[UnavailableScript]]), the first in the order the scripts arrived, as in the removed flat
    * check. The scripts are read only where the data and its hash are both present, the reference's
    * order; the removed flat check read them first, which differed only where the decoder gives no
    * verdict: there, data without its hash is this predicate's `MissingTxBodyMetadataHash` and was
    * the flat check's defect.
    */
  def validateMetadata[E <: EraTag, L <: TxLevel](
      decoder: ScriptDecoder[Id],
      pp: PParams[E],
      stAnnTx: StAnnTx[L, E]
  )(using
      t: EraTx[E],
      l: t.bodyOf.Level[L],
      p: EraPParams[E]
  ): Either[LedgerDefect, Test[MetadataFailure[E]]] =
    val tx = t.txStAnnTx(stAnnTx)
    val txBody = t.body(tx)
    val pv = p.ppProtocolVersionL.get(pp)
    (t.bodyOf.auxDataHash(txBody), t.auxData(tx)) match
      case (None, None) => Right(Test.pass)
      case (Some(mdh), None) =>
        Right(Test.failureUnless(false, new ShelleyUtxowPredFailure.MissingTxMetadata[E](mdh)))
      case (None, Some(md)) =>
        Right(
          Test.failureUnless(
            false,
            new ShelleyUtxowPredFailure.MissingTxBodyMetadataHash[E](
              EraTxAuxData.hashTxAuxData(md)(using t.auxDataOf)
            )
          )
        )
      case (Some(mdh), Some(md)) =>
        val computed = EraTxAuxData.hashTxAuxData(md)(using t.auxDataOf)
        t.auxDataOf
          .validateTxAuxData(decoder, t.cacheStAnnTx(stAnnTx), pv, md)
          .leftMap(unavailable(t.bodyOf.id(txBody)))
          .map(valid =>
            Test.all[MetadataFailure[E]](
              Test.failureUnless(
                computed == mdh,
                new ShelleyUtxowPredFailure.ConflictingMetadataHash[E](Mismatch(mdh, computed))
              ),
              Test.failureUnless(valid, new ShelleyUtxowPredFailure.InvalidMetadata[E]())
            )
          )

  /** `transitionRulesUTXOW` (`Shelley/Rules/Utxow.hs:270-326`, cardano-ledger f649f975; the same at
    * 9df9f98c, `:281-337`), the UTXOW of Shelley, Allegra and Mary (`STS (UTXOW era)`, `:339-363`;
    * Allegra's, which Mary's is, `Allegra/Rules/Utxow.hs:43-71`): every native script provided that
    * does not hold, the missing then the extraneous scripts, the signatures, the witnesses needed,
    * the auxiliary data and the MIR quorum, every failure recorded in that order and injected into
    * the era's own (the identity, [[InjectUtxowFailure.shelley]]); then the era's UTXO as a
    * sub-rule (`trans @(EraRule "UTXO" era)`, `utxoRule`: [[UtxoRule.shelleyEra]],
    * [[UtxoRule.allegraEra]], [[UtxoRule.maryEra]]), its failures and events embedded in UTXOW's
    * ([[EmbedUtxoInUtxow]]). The native scripts, the signatures and the auxiliary data run only
    * when the policy validates the signal (`runTestOnSignal`). The scripts provided are the
    * witnesses' (`getScriptsProvided`) and the scripts needed Shelley's form (`ScriptsNeeded era ~
    * ShelleyScriptsNeeded era`, `needed`). Shelley's MultiSig and Allegra's and Mary's Timelock are
    * evaluated by the era's `validateNativeScript` ([[EraTx]]). The reference's `ShelleyEraTxBody`
    * constraint is read only for the MIR certificates (`getMirTxCert`), which `tc` gives here.
    *
    * The UTxO set the predicates read is the outputs of the body's inputs read from the store, all
    * of what they read of it (`getScriptsNeeded` and `getWitsVKeyNeeded` read the spent outputs
    * alone; `getScriptsProvided` reads none), where the reference reads the whole set
    * (`utxosUtxo`). Under `ValidateNone` the predicates and all they alone read are skipped, the
    * spent outputs unread and no key hashed, as the reference's lazy bindings leave them; UTXO runs
    * either way. The node's signature checks are `verdicts` and its script decoder `decoder`. A
    * signature check with no verdict and a script the decoder gives no verdict for are raised as
    * the node's defects (`LedgerDefect`), as the flat rule raises them; UTXO raises its own.
    */
  def transitionRulesUTXOW[F[_]: Monad, E <: EraTag](
      env: UtxoEnv[E],
      stAnnTx: StAnnTx[TxLevel.Top, E],
      context: UtxoContext[E],
      verdicts: Verdicts,
      decoder: ScriptDecoder[Id]
  )(using
      e: EraUTxO[E],
      c: EraCertState[E],
      p: EraPParams[E],
      tc: ShelleyEraTxCertToBabbage[E],
      needed: ScriptsNeeded[E] =:= ShelleyScriptsNeeded[E],
      signers: Set[Bytes] =:= MirSigners[E],
      shelleyW: InjectUtxowFailure[ShelleyUtxowPredFailure[E], E],
      embedUtxo: EmbedUtxoInUtxow[E],
      utxoRule: UtxoRule[F, E],
      ask: Ask[F, Globals],
      state: Stateful[F, UTxOState[E]],
      judge: Judge[F, UtxowPredFailure[E]],
      events: Tell[F, Chain[UtxowEvent[E]]],
      defect: Raise[F, LedgerDefect],
      stored: StoredOutputs[F, E]
  ): F[Unit] =
    val t = e.txOf
    val top = t.bodyOf.top
    val tx = t.txStAnnTx[TxLevel.Top](stAnnTx)(using top)
    val txBody = t.body[TxLevel.Top](tx)(using top)
    // what only the predicates read: the hashes of the witnesses' keys, and (in `predicates`) the
    // spent outputs and the scripts provided and needed, each computed only when the judgment checks
    // predicates (`ValidateNone`, [[Sts.validating]]), as the reference's lazy bindings are; so is
    // every predicate's condition: no signature is verified and no script decoded otherwise
    lazy val witsKeyHashes =
      EraTxWits.keyHashWitnessesTxWits[E](t.wits[TxLevel.Top](tx)(using top))(using
        t.witsOf
      )
    def test[A](t: => Test[A])(using inject: InjectUtxowFailure[A, E]): F[Unit] =
      Sts.runTest[F, UtxowPredFailure[E]](t.leftMap(_.map(inject.injectFailure)))
    def checked[A](t: => Either[LedgerDefect, Test[A]])(using InjectUtxowFailure[A, E]): F[Unit] =
      Sts.validating[F, UtxowPredFailure[E]](Sts.lift[F, LedgerDefect, Test[A]](t).flatMap(test(_)))
    def onSignal(fa: => F[Unit]): F[Unit] = context.validation match
      case xyz.kd5ujc.scarab.ledger.TxEnv.Validation.All       => fa
      case xyz.kd5ujc.scarab.ledger.TxEnv.Validation.NonStatic => Monad[F].unit
    given Judge[F, UtxoPredFailure[E]] = judge.contramap(embedUtxo.wrapFailed)
    given Tell[F, Chain[UtxoEvent[E]]] = new Tell[F, Chain[UtxoEvent[E]]]:
      val functor: cats.Functor[F] = events.functor
      def tell(l: Chain[UtxoEvent[E]]): F[Unit] = events.tell(l.map(embedUtxo.wrapEvent))
    def predicates: F[Unit] = for
      utxoState <- state.get
      utxo <- stored.readAt(utxoState.utxo.utxo, t.bodyOf.allInputs(txBody))
      scriptsProvided = e.getScriptsProvided[TxLevel.Top](utxo, tx)(using e.txOf.bodyOf.top)
      _ <- onSignal(
        test(validateFailedNativeScripts[E, TxLevel.Top](scriptsProvided, tx)(using t, top))
      )
      scriptsNeeded = needed(
        e.getScriptsNeeded[TxLevel.Top](utxo, txBody)(using e.txOf.bodyOf.top)
      )
      _ <- test(validateMissingScripts[E](scriptsNeeded.scriptHashes, scriptsProvided))
      _ <- onSignal(checked(validateVerifiedWits[E, TxLevel.Top](tx, verdicts)(using t, top)))
      _ <- test(
        validateNeededWitnesses[E, TxLevel.Top](witsKeyHashes, env.certState, utxo, txBody)(using
          e,
          e.txOf.bodyOf.top
        )
      )
      _ <- onSignal(
        checked(validateMetadata[E, TxLevel.Top](decoder, env.pp, stAnnTx)(using t, top))
      )
      globals <- ask.ask
      _ <- test(
        validateMIRInsufficientGenesisSigs[E](
          c.certDStateL.get(env.certState).genDelegs,
          globals.quorum,
          witsKeyHashes,
          tx
        )(using t, tc, signers)
      )
    yield ()
    Sts.validating[F, UtxowPredFailure[E]](predicates) >>
      judge.nest(utxoRule.utxoTransition(env, stAnnTx, context))

/** Alonzo's predicates of UTXOW (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxow.hs`,
  * cardano-ledger f649f975).
  */
object AlonzoUtxow:
  /** The failures [[missingRequiredDatums]] reports, the domain of an injection it asks for. */
  type DatumsFailure[E <: EraTag] = AlonzoUtxowPredFailure.UnspendableUTxONoDatumHash[E] |
    AlonzoUtxowPredFailure.MissingRequiredDatums[E] |
    AlonzoUtxowPredFailure.NotAllowedSupplementalDatums[E]

  /** The failures [[hasExactSetOfRedeemers]] reports. */
  type RedeemersFailure[E <: EraTag] = AlonzoUtxowPredFailure.ExtraRedeemers[E] |
    AlonzoUtxowPredFailure.MissingRedeemers[E]

  /** The failures [[checkScriptIntegrityHash]] reports. */
  type IntegrityFailure[E <: EraTag] = AlonzoUtxowPredFailure.PPViewHashesDontMatch[E] |
    AlonzoUtxowPredFailure.ScriptIntegrityHashMismatch[E]

  /** `missingRequiredDatums` (`Alonzo/Rules/Utxow.hs:210-234`, cardano-ledger f649f975): the spent
    * Plutus outputs that need a datum and have none (`UnspendableUTxONoDatumHash`), the datums the
    * spent outputs name that the witnesses lack (`MissingRequiredDatums`, with the witnesses'
    * hashes), and the witnesses' other datums that are not supplemental
    * (`NotAllowedSupplementalDatums`, with the supplemental ones), in that order.
    */
  def missingRequiredDatums[E <: EraTag, L <: TxLevel](
      scriptsProvided: ScriptsProvided[E],
      utxo: UTxO[E],
      tx: Tx[L, E]
  )(using
      t: AlonzoEraTx[E],
      l: t.bodyOf.Level[L],
      u: AlonzoEraUTxO[E],
      lu: u.txOf.bodyOf.Level[L]
  ): Test[DatumsFailure[E]] =
    missingRequiredDatumsAllowing[E, L](
      scriptsProvided,
      utxo,
      tx,
      u.getSupplementalDataHashes[L](utxo, t.body[L](tx))
    )

  /** [[missingRequiredDatums]] with the supplemental datums allowed given: those
    * `getSupplementalDataHashes` gives of the body, or, for Dijkstra's UTXOW in the legacy mode,
    * those of the body with its sub-transactions taken out (`Dijkstra/Rules/Utxow.hs:281-285`,
    * cardano-ledger 9df9f98c,
    * [[xyz.kd5ujc.scarab.ledger.era.dijkstra.DijkstraUTxO.getDijkstraSupplementalDataHashesWithoutSubTransactions]]),
    * the only part of the transaction the sub-transactions change here.
    */
  def missingRequiredDatumsAllowing[E <: EraTag, L <: TxLevel](
      scriptsProvided: ScriptsProvided[E],
      utxo: UTxO[E],
      tx: Tx[L, E],
      allowedSupplementalDataHashes: Set[Bytes]
  )(using t: AlonzoEraTx[E], l: t.bodyOf.Level[L]): Test[DatumsFailure[E]] =
    val txBody = t.body[L](tx)
    val (inputHashes, txInsNoDataHash) = AlonzoUTxO.getInputDataHashesTxBody[E, L](
      utxo,
      txBody,
      scriptsProvided
    )(using t.bodyOf, l, t.bodyOf.outputsOf, t.witsOf.scriptsOf)
    val txHashes: Set[Bytes] = t.witsOf.datsTxWits(t.wits[L](tx)).datums.keySet
    val unmatchedDatumHashes = inputHashes -- txHashes
    val supplimentalDatumHashes = txHashes -- inputHashes
    val (okSupplimentalDHs, notOkSupplimentalDHs) =
      supplimentalDatumHashes.partition(allowedSupplementalDataHashes.contains)
    Test.all[DatumsFailure[E]](
      Test.failureOnJust(
        NonEmptySet.fromSet(SortedSet.from(txInsNoDataHash)(using TxIn.given_Ordering_TxIn))
      )(
        new AlonzoUtxowPredFailure.UnspendableUTxONoDatumHash[E](_)
      ),
      Test.failureOnJust(hashes(unmatchedDatumHashes))(
        new AlonzoUtxowPredFailure.MissingRequiredDatums[E](_, txHashes)
      ),
      Test.failureOnJust(hashes(notOkSupplimentalDHs))(
        new AlonzoUtxowPredFailure.NotAllowedSupplementalDatums[E](_, okSupplimentalDHs)
      )
    )

  /** `hasExactSetOfRedeemers` (`Alonzo/Rules/Utxow.hs:239-262`, cardano-ledger f649f975): the
    * redeemers are exactly those of the purposes needed whose script provided is a Plutus script.
    * The redeemers no such purpose names, in their map's order (`ExtraRedeemers`), then the
    * purposes needed that no redeemer names, as items (`toAsItem`), in the order of the scripts
    * needed with their scripts' hashes (`MissingRedeemers`). The purposes change form through the
    * script class's `hoistPlutusPurpose` ([[AlonzoEraScript]]).
    */
  def hasExactSetOfRedeemers[E <: EraTag, L <: TxLevel](
      tx: Tx[L, E],
      scriptsProvided: ScriptsProvided[E],
      scriptsNeeded: AlonzoScriptsNeeded[E]
  )(using
      t: AlonzoEraTx[E],
      l: t.bodyOf.Level[L],
      s: AlonzoEraScript[E]
  ): Test[RedeemersFailure[E]] =
    given EraScript[E] = t.witsOf.scriptsOf
    val toAsIx = s.hoistPlutusPurpose[AsIxItem, AsIx](
      [ix, it] => (asIxItem: AsIxItem[ix, it]) => AsIxItem.toAsIx(asIxItem)
    )
    val toAsItem = s.hoistPlutusPurpose[AsIxItem, AsItem](
      [ix, it] => (asIxItem: AsIxItem[ix, it]) => AsIxItem.toAsItem(asIxItem)
    )
    val redeemersNeeded = scriptsNeeded.unAlonzoScriptsNeeded.flatMap { (sp, sh) =>
      scriptsProvided.unScriptsProvided
        .get(sh)
        .filterNot(EraScript.isNativeScript[E](_))
        .map(_ => (toAsIx(sp), (sp, sh)))
    }
    val (extraRdmrs, missingRdmrs) =
      extSymmetricDifference(
        t.witsOf.rdmrsTxWits(t.wits[L](tx)).entries.keys.toVector,
        identity,
        redeemersNeeded,
        _._1
      )
    Test.all[RedeemersFailure[E]](
      Test.failureOnJust(NonEmptyList.fromList(extraRdmrs.toList))(
        new AlonzoUtxowPredFailure.ExtraRedeemers[E](_)
      ),
      Test.failureOnJust(
        NonEmptyList.fromList(
          missingRdmrs.toList.map((_, needed) => (toAsItem(needed._1), needed._2))
        )
      )(new AlonzoUtxowPredFailure.MissingRedeemers[E](_))
    )

  /** `extSymmetricDifference` (`Alonzo/Rules/Utxow.hs:378-383`, cardano-ledger f649f975): the
    * elements of each list whose key the other list lacks, each list's order and duplicates kept.
    */
  def extSymmetricDifference[A, B, K](
      as: Vector[A],
      fa: A => K,
      bs: Vector[B],
      fb: B => K
  ): (Vector[A], Vector[B]) =
    val intersection = as.map(fa).toSet.intersect(bs.map(fb).toSet)
    val extraA = as.filterNot(x => intersection.contains(fa(x)))
    val extraB = bs.filterNot(x => intersection.contains(fb(x)))
    (extraA, extraB)

  /** `checkScriptIntegrityHash` (`Alonzo/Rules/Utxow.hs:266-286`, cardano-ledger f649f975): the
    * body's script integrity hash is the hash of `scriptIntegrity` (none for none). A mismatch is
    * `PPViewHashesDontMatch` below protocol version 11, and from 11 `ScriptIntegrityHashMismatch`
    * with the bytes the expected hash is over.
    */
  def checkScriptIntegrityHash[E <: EraTag, L <: TxLevel](
      tx: Tx[L, E],
      pp: PParams[E],
      scriptIntegrity: Option[ScriptIntegrity[E]]
  )(using
      t: AlonzoEraTx[E],
      p: EraPParams[E],
      era: Era[E],
      l: t.bodyOf.Level[L]
  ): Test[IntegrityFailure[E]] =
    val computedScriptIntegrityHash = scriptIntegrity.map(ScriptIntegrity.hashScriptIntegrity(_))
    val suppliedScriptIntegrityHash = t.bodyOf.scriptIntegrityHash[L](t.body[L](tx))
    val expectedScriptIntegrity = scriptIntegrity.map(ScriptIntegrity.originalBytes(_))
    val mismatch =
      Mismatch[RelEQ, Option[Bytes]](suppliedScriptIntegrityHash, computedScriptIntegrityHash)
    Test.failureUnless[IntegrityFailure[E]](
      suppliedScriptIntegrityHash == computedScriptIntegrityHash,
      if p.ppProtocolVersionL.get(pp).pvMajor.value < 11 then
        new AlonzoUtxowPredFailure.PPViewHashesDontMatch[E](mismatch)
      else
        new AlonzoUtxowPredFailure.ScriptIntegrityHashMismatch[E](mismatch, expectedScriptIntegrity)
    )

  /** `alonzoStyleWitness` (`Alonzo/Rules/Utxow.hs:294-374`, cardano-ledger f649f975; the same at
    * 9df9f98c, `:306-386`), Alonzo's UTXOW (`STS (UTXOW era)`, `:388-414`): every native script
    * provided that does not hold, the missing then the extraneous scripts, the datums, the
    * redeemers, the signatures, the witnesses needed, the MIR quorum, the auxiliary data and the
    * script integrity hash, every failure recorded in that order and injected into the era's own;
    * then the era's UTXO as a sub-rule (`utxoRule`, [[UtxoRule.alonzoEra]]), its failures and
    * events embedded in UTXOW's ([[EmbedUtxoInUtxow]]). The native scripts, the signatures and the
    * auxiliary data run only when the policy validates the signal (`runTestOnSignal`). Alonzo's
    * scripts are the witnesses' alone, so the scripts provided are the needed ones exactly, where
    * Babbage's take off the reference scripts (`babbageMissingScripts`) and check the needed native
    * ones alone, under every policy (`validateFailedBabbageScripts`).
    *
    * The UTxO set the predicates read, the verdicts, the decoder and the defects are as in
    * Babbage's ([[BabbageUtxow.babbageUtxowTransition]]): the outputs of the body's inputs and
    * collateral inputs are read from the store.
    */
  def alonzoStyleWitness[F[_]: Monad, E <: EraTag](
      env: UtxoEnv[E],
      stAnnTx: StAnnTx[TxLevel.Top, E],
      context: UtxoContext[E],
      verdicts: Verdicts,
      decoder: ScriptDecoder[Id]
  )(using
      e: EraUTxO[E],
      t: AlonzoEraTx[E],
      w: AlonzoEraTxWits[E],
      pa: AlonzoEraPParams[E],
      u: AlonzoEraUTxO[E],
      sc: AlonzoEraScript[E],
      c: EraCertState[E],
      tc: ShelleyEraTxCertToBabbage[E],
      era: Era[E],
      needed: ScriptsNeeded[E] =:= AlonzoScriptsNeeded[E],
      signers: Set[Bytes] =:= MirSigners[E],
      shelleyW: InjectUtxowFailure[ShelleyUtxowPredFailure[E], E],
      alonzoW: InjectUtxowFailure[AlonzoUtxowPredFailure[E], E],
      embedUtxo: EmbedUtxoInUtxow[E],
      utxoRule: UtxoRule[F, E],
      ask: Ask[F, Globals],
      state: Stateful[F, UTxOState[E]],
      judge: Judge[F, UtxowPredFailure[E]],
      events: Tell[F, Chain[UtxowEvent[E]]],
      defect: Raise[F, LedgerDefect],
      stored: StoredOutputs[F, E]
  ): F[Unit] =
    val top = t.bodyOf.top
    val tx = t.txStAnnTx[TxLevel.Top](stAnnTx)(using top)
    val txBody = t.body[TxLevel.Top](tx)(using top)
    val wits = t.wits[TxLevel.Top](tx)(using top)
    val pp = env.pp
    val witsKeyHashes = EraTxWits.keyHashWitnessesTxWits[E](wits)(using t.witsOf)
    val scriptsProvided = u.scriptsProvidedStAnnTx[TxLevel.Top](stAnnTx)(using u.txOf.bodyOf.top)
    val scriptsNeeded = u.scriptsNeededStAnnTx[TxLevel.Top](stAnnTx)(using u.txOf.bodyOf.top)
    val scriptsHashesNeeded = e.getScriptsHashesNeeded(scriptsNeeded)
    val genDelegs = c.certDStateL.get(env.certState).genDelegs
    def test[A](t: Test[A])(using inject: InjectUtxowFailure[A, E]): F[Unit] =
      Sts.runTest[F, UtxowPredFailure[E]](t.leftMap(_.map(inject.injectFailure)))
    def checked[A](t: Either[LedgerDefect, Test[A]])(using InjectUtxowFailure[A, E]): F[Unit] =
      Sts.lift[F, LedgerDefect, Test[A]](t).flatMap(test(_))
    def onSignal(fa: => F[Unit]): F[Unit] = context.validation match
      case xyz.kd5ujc.scarab.ledger.TxEnv.Validation.All       => fa
      case xyz.kd5ujc.scarab.ledger.TxEnv.Validation.NonStatic => Monad[F].unit
    given Judge[F, UtxoPredFailure[E]] = judge.contramap(embedUtxo.wrapFailed)
    given Tell[F, Chain[UtxoEvent[E]]] = new Tell[F, Chain[UtxoEvent[E]]]:
      val functor: cats.Functor[F] = events.functor
      def tell(l: Chain[UtxoEvent[E]]): F[Unit] = events.tell(l.map(embedUtxo.wrapEvent))
    for
      utxoState <- state.get
      utxo <- stored.readAt(utxoState.utxo.utxo, t.bodyOf.allInputs(txBody))
      _ <- onSignal(
        test(
          ShelleyUtxow.validateFailedNativeScripts[E, TxLevel.Top](scriptsProvided, tx)(using
            t,
            top
          )
        )
      )
      _ <- test(ShelleyUtxow.validateMissingScripts[E](scriptsHashesNeeded, scriptsProvided))
      _ <- test(
        missingRequiredDatums[E, TxLevel.Top](scriptsProvided, utxo, tx)(using
          t,
          top,
          u,
          u.txOf.bodyOf.top
        )
      )
      _ <- test(
        hasExactSetOfRedeemers[E, TxLevel.Top](tx, scriptsProvided, needed(scriptsNeeded))(using
          t,
          top,
          sc
        )
      )
      _ <- onSignal(
        checked(ShelleyUtxow.validateVerifiedWits[E, TxLevel.Top](tx, verdicts)(using t, top))
      )
      _ <- test(
        ShelleyUtxow
          .validateNeededWitnesses[E, TxLevel.Top](witsKeyHashes, env.certState, utxo, txBody)(using
            e,
            e.txOf.bodyOf.top
          )
      )
      globals <- ask.ask
      _ <- test(
        ShelleyUtxow
          .validateMIRInsufficientGenesisSigs[E](genDelegs, globals.quorum, witsKeyHashes, tx)
      )
      _ <- onSignal(
        checked(ShelleyUtxow.validateMetadata[E, TxLevel.Top](decoder, pp, stAnnTx)(using t, top))
      )
      _ <- test(
        checkScriptIntegrityHash[E, TxLevel.Top](
          tx,
          pp,
          ScriptIntegrity.mkScriptIntegrityWith[E, TxLevel.Top](context.languageViews)(
            pp,
            tx,
            u.plutusLanguagesUsedStAnnTx[TxLevel.Top](stAnnTx)(using u.txOf.bodyOf.top)
          )(using t, pa, w, top)
        )(using t, summon[EraPParams[E]], era, top)
      )
      _ <- judge.nest(utxoRule.utxoTransition(env, stAnnTx, context))
    yield ()

/** Babbage's predicates of UTXOW (`eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxow.hs`,
  * cardano-ledger f649f975).
  */
object BabbageUtxow:
  /** The failures [[validateScriptsWellFormedTxOuts]] reports, the domain of an injection it asks
    * for.
    */
  type WellFormedFailure[E <: EraTag] = BabbageUtxowPredFailure.MalformedScriptWitnesses[E] |
    BabbageUtxowPredFailure.MalformedReferenceScripts[E]

  /** `babbageMissingScripts` (`Babbage/Rules/Utxow.hs:193-208`, cardano-ledger f649f975): the
    * scripts received are exactly the needed ones less those the reference inputs and the inputs
    * provide. The extraneous first, then the missing, Shelley's failures. The parameters are
    * unused, as in the reference.
    */
  def babbageMissingScripts[E <: EraTag](
      pp: PParams[E],
      sNeeded: Set[Bytes],
      sRefs: Set[Bytes],
      sReceived: Set[Bytes]
  ): Test[ShelleyUtxowPredFailure[E]] =
    val _ = pp
    val neededNonRefs = sNeeded -- sRefs
    val missing = neededNonRefs -- sReceived
    val extra = sReceived -- neededNonRefs
    Test.all(
      Test.failureOnJust(hashes(extra))(ShelleyUtxowPredFailure.ExtraneousScriptWitnessesUTXOW(_)),
      Test.failureOnJust(hashes(missing))(ShelleyUtxowPredFailure.MissingScriptWitnessesUTXOW(_))
    )

  /** `validateFailedBabbageScripts` (`Babbage/Rules/Utxow.hs:211-231`, cardano-ledger f649f975):
    * the needed native scripts among those the transaction can use that do not hold
    * (`validateNativeScript`), in the map's order, Shelley's `ScriptWitnessNotValidatingUTXOW`.
    */
  def validateFailedBabbageScripts[E <: EraTag, L <: TxLevel](
      tx: Tx[L, E],
      scriptsProvided: ScriptsProvided[E],
      neededHashes: Set[Bytes]
  )(using
      t: EraTx[E],
      l: t.bodyOf.Level[L]
  ): Test[ShelleyUtxowPredFailure.ScriptWitnessNotValidatingUTXOW[E]] =
    val s = t.witsOf.scriptsOf
    val failedScripts = scriptsProvided.unScriptsProvided.filter((scriptHash, script) =>
      s.getNativeScript(script)
        .exists(native =>
          neededHashes.contains(scriptHash) && !t.validateNativeScript[L](tx, native)
        )
    )
    Test.failureOnJust(hashes(failedScripts.keySet))(
      new ShelleyUtxowPredFailure.ScriptWitnessNotValidatingUTXOW[E](_)
    )

  /** `validateScriptsWellFormed` (`Babbage/Rules/Utxow.hs:234-251`, cardano-ledger f649f975): the
    * scripts of the witnesses and the reference scripts of the outputs, the collateral return's
    * included, are well formed, with the annotated transaction's cache.
    */
  def validateScriptsWellFormed[E <: EraTag](
      decoder: ScriptDecoder[Id],
      pp: PParams[E],
      stAnnTx: StAnnTx[TxLevel.Top, E]
  )(using
      t: EraTx[E],
      b: BabbageEraTxBody[E],
      s: AlonzoEraScript[E],
      p: EraPParams[E],
      cache: StAnnTxCache[E] =:= Map[Bytes, SupportedPlutusRunnable[E]]
  ): Either[LedgerDefect, Test[WellFormedFailure[E]]] =
    val top = t.bodyOf.top
    val tx = t.txStAnnTx(stAnnTx)(using top)
    val txBody = t.body(tx)(using top)
    val normalOuts = b.outputs(txBody)(using b.top)
    val returnOut = b.collateralReturn(txBody)
    val wits = t.wits(tx)(using top)
    val witScripts = t.witsOf.scriptTxWits(wits)
    // the witnesses' scripts in the order they arrived, which only the choice of the first script
    // the decoder gives no verdict for reads
    val inArrival = ListMap.from(
      t.witsOf.scriptTxWitsArrival(wits).flatMap(h => witScripts.get(h).map(h -> _))
    )
    validateScriptsWellFormedTxOuts(
      decoder,
      cache(t.cacheStAnnTx(stAnnTx)(using top)),
      pp,
      inArrival,
      normalOuts ++ returnOut.toVector
    )(using b.outputsOf, s, p).leftMap(unavailable(t.bodyOf.id(txBody)(using top)))

  /** `validateScriptsWellFormedTxOuts` (`Babbage/Rules/Utxow.hs:254-276`, cardano-ledger f649f975):
    * the witnesses' scripts that are not valid (`MalformedScriptWitnesses`), then the outputs'
    * reference scripts, by their hashes (`MalformedReferenceScripts`), both reported, each script
    * checked by `isValidScript`. The first script the decoder gives no verdict for is returned, in
    * the order the scripts are visited: the witnesses' in the map's order
    * ([[validateScriptsWellFormed]] gives the order they arrived), then the outputs' in the
    * outputs' order, the collateral return's last, as the removed flat check visited them; the
    * reference's decoding always gives a verdict, so it has no such choice.
    */
  def validateScriptsWellFormedTxOuts[E <: EraTag](
      decoder: ScriptDecoder[Id],
      plutusScriptsCache: Map[Bytes, SupportedPlutusRunnable[E]],
      pp: PParams[E],
      witScripts: Map[Bytes, Script[E]],
      txOuts: Iterable[TxOut[E]]
  )(using
      o: BabbageEraTxOut[E],
      s: AlonzoEraScript[E],
      p: EraPParams[E]
  ): Either[UnavailableScript, Test[WellFormedFailure[E]]] =
    val pv = p.ppProtocolVersionL.get(pp)
    def filterInvalidScripts(
        scripts: Map[Bytes, Script[E]]
    ): Either[UnavailableScript, Set[Bytes]] =
      scripts.toVector
        .traverse((scriptHash, script) =>
          AlonzoTxAuxData
            .isValidScript(decoder, plutusScriptsCache, pv, scriptHash, script)
            .map(valid => Option.unless(valid)(scriptHash))
        )
        .map(_.flatten.toSet)
    val refScripts = ListMap.from(
      txOuts.toVector
        .flatMap(o.referenceScript)
        .map(script => s.hashScript(script) -> script)
        .distinctBy(_._1)
    )
    for
      witnesses <- filterInvalidScripts(witScripts)
      references <- filterInvalidScripts(refScripts)
    yield Test.all[WellFormedFailure[E]](
      Test.failureOnJust(hashes(witnesses))(
        new BabbageUtxowPredFailure.MalformedScriptWitnesses[E](_)
      ),
      Test.failureOnJust(hashes(references))(
        new BabbageUtxowPredFailure.MalformedReferenceScripts[E](_)
      )
    )

  /** `babbageUtxowMirTransition` (`Babbage/Rules/Utxow.hs:283-305`, cardano-ledger f649f975; the
    * same at 9df9f98c, `:298-320`): the MIR quorum (`validateMIRInsufficientGenesisSigs`) over the
    * genesis delegations of the certificate state of the environment and the hashes of the keys
    * that signed (`keyHashWitnessesTxWits`), with the quorum of `Globals`, its failure recorded and
    * injected into the era's own.
    */
  def babbageUtxowMirTransition[F[_]: Monad, E <: EraTag](
      env: UtxoEnv[E],
      stAnnTx: StAnnTx[TxLevel.Top, E]
  )(using
      t: AlonzoEraTx[E],
      c: EraCertState[E],
      tc: ShelleyEraTxCertToBabbage[E],
      signers: Set[Bytes] =:= MirSigners[E],
      shelleyW: InjectUtxowFailure[ShelleyUtxowPredFailure[E], E],
      ask: Ask[F, Globals],
      judge: Judge[F, UtxowPredFailure[E]]
  ): F[Unit] =
    val top = t.bodyOf.top
    val tx = t.txStAnnTx[TxLevel.Top](stAnnTx)(using top)
    val genDelegs = c.certDStateL.get(env.certState).genDelegs
    val witsKeyHashes =
      EraTxWits.keyHashWitnessesTxWits[E](t.wits[TxLevel.Top](tx)(using top))(using t.witsOf)
    ask.ask.flatMap(globals =>
      Sts.runTest[F, UtxowPredFailure[E]](
        ShelleyUtxow
          .validateMIRInsufficientGenesisSigs[E](genDelegs, globals.quorum, witsKeyHashes, tx)
          .leftMap(_.map(shelleyW.injectFailure))
      )
    )

  /** Babbage's UTXOW (`STS (UTXOW era)`, `Babbage/Rules/Utxow.hs:395-425`, cardano-ledger f649f975;
    * `:410-440` at 9df9f98c): `babbageUtxowMirTransition >> babbageUtxowTransition`, the MIR
    * quorum's failure recorded before the others, with Babbage's UTXO under it
    * ([[UtxoRule.babbageEra]]). Conway's UTXOW is [[babbageUtxowTransition]] alone.
    */
  def utxowTransition[F[_]: Monad](
      env: UtxoEnv[Babbage],
      stAnnTx: StAnnTx[TxLevel.Top, Babbage],
      context: UtxoContext[Babbage],
      verdicts: Verdicts,
      decoder: ScriptDecoder[Id]
  )(using
      ask: Ask[F, Globals],
      utxoRule: UtxoRule[F, Babbage],
      state: Stateful[F, UTxOState[Babbage]],
      judge: Judge[F, UtxowPredFailure[Babbage]],
      events: Tell[F, Chain[UtxowEvent[Babbage]]],
      defect: Raise[F, LedgerDefect],
      stored: StoredOutputs[F, Babbage]
  ): F[Unit] =
    babbageUtxowMirTransition[F, Babbage](env, stAnnTx) >>
      babbageUtxowTransition[F, Babbage](env, stAnnTx, context, verdicts, decoder)

  /** `babbageUtxowTransition` (`Babbage/Rules/Utxow.hs:308-391`, cardano-ledger f649f975; the same
    * at 9df9f98c, `:323-406`), the UTXOW transition Babbage and Conway run: the failing needed
    * native scripts, the missing and extraneous scripts beside the reference scripts, the datums,
    * the redeemers, the signatures, the witnesses needed, the auxiliary data, the well-formed
    * scripts and the script integrity hash, every failure recorded in that order and injected into
    * the era's own; then the era's UTXO as a sub-rule (`trans @(EraRule "UTXO" era)`, `utxoRule`),
    * its failures and events embedded in UTXOW's ([[EmbedUtxoInUtxow]]). The signatures, the
    * auxiliary data and the well-formed scripts run only when the policy validates the signal
    * (`runTestOnSignal`). It asks for the classes the reference's constraints name
    * (`BabbageEraTxBody`, `AlonzoEraUTxO`, `AlonzoEraTx` and the script class its redeemers'
    * purposes need), and nothing of UTXO's: Babbage's MIR quorum runs before it in Babbage's UTXOW
    * ([[utxowTransition]]), and Conway's UTXOW is this alone.
    *
    * The UTxO set the predicates read is the outputs of the body's inputs, collateral inputs and
    * reference inputs read from the store, as UTXO's ([[ConwayUtxo.conwayUtxoTransition]]). The
    * node's signature checks are `verdicts` and its script decoder `decoder`. A signature check
    * with no verdict and a script the decoder gives no verdict for are raised as the node's defects
    * (`LedgerDefect`), as the flat rule raises them; UTXO raises its own.
    */
  def babbageUtxowTransition[F[_]: Monad, E <: EraTag](
      env: UtxoEnv[E],
      stAnnTx: StAnnTx[TxLevel.Top, E],
      context: UtxoContext[E],
      verdicts: Verdicts,
      decoder: ScriptDecoder[Id]
  )(using
      e: EraUTxO[E],
      t: AlonzoEraTx[E],
      b: BabbageEraTxBody[E],
      w: AlonzoEraTxWits[E],
      pa: AlonzoEraPParams[E],
      u: AlonzoEraUTxO[E],
      sc: AlonzoEraScript[E],
      era: Era[E],
      needed: ScriptsNeeded[E] =:= AlonzoScriptsNeeded[E],
      cached: StAnnTxCache[E] =:= Map[Bytes, SupportedPlutusRunnable[E]],
      shelleyW: InjectUtxowFailure[ShelleyUtxowPredFailure[E], E],
      alonzoW: InjectUtxowFailure[AlonzoUtxowPredFailure[E], E],
      babbageW: InjectUtxowFailure[BabbageUtxowPredFailure[E], E],
      embedUtxo: EmbedUtxoInUtxow[E],
      utxoRule: UtxoRule[F, E],
      state: Stateful[F, UTxOState[E]],
      judge: Judge[F, UtxowPredFailure[E]],
      events: Tell[F, Chain[UtxowEvent[E]]],
      defect: Raise[F, LedgerDefect],
      stored: StoredOutputs[F, E]
  ): F[Unit] =
    val top = t.bodyOf.top
    val tx = t.txStAnnTx[TxLevel.Top](stAnnTx)(using top)
    val txBody = t.body[TxLevel.Top](tx)(using top)
    val wits = t.wits[TxLevel.Top](tx)(using top)
    val pp = env.pp
    val witsKeyHashes = EraTxWits.keyHashWitnessesTxWits[E](wits)(using t.witsOf)
    val inputs =
      b.referenceInputs[TxLevel.Top](txBody)(using b.top) ++ b.inputs[TxLevel.Top](txBody)(using
        b.top
      )
    val scriptsNeeded = u.scriptsNeededStAnnTx[TxLevel.Top](stAnnTx)(using u.txOf.bodyOf.top)
    val scriptsProvided = u.scriptsProvidedStAnnTx[TxLevel.Top](stAnnTx)(using u.txOf.bodyOf.top)
    val scriptHashesNeeded = e.getScriptsHashesNeeded(scriptsNeeded)
    def test[A](t: Test[A])(using inject: InjectUtxowFailure[A, E]): F[Unit] =
      Sts.runTest[F, UtxowPredFailure[E]](t.leftMap(_.map(inject.injectFailure)))
    def checked[A](t: Either[LedgerDefect, Test[A]])(using InjectUtxowFailure[A, E]): F[Unit] =
      Sts.lift[F, LedgerDefect, Test[A]](t).flatMap(test(_))
    def onSignal(fa: => F[Unit]): F[Unit] = context.validation match
      case xyz.kd5ujc.scarab.ledger.TxEnv.Validation.All       => fa
      case xyz.kd5ujc.scarab.ledger.TxEnv.Validation.NonStatic => Monad[F].unit
    given Judge[F, UtxoPredFailure[E]] = judge.contramap(embedUtxo.wrapFailed)
    given Tell[F, Chain[UtxoEvent[E]]] = new Tell[F, Chain[UtxoEvent[E]]]:
      val functor: cats.Functor[F] = events.functor
      def tell(l: Chain[UtxoEvent[E]]): F[Unit] = events.tell(l.map(embedUtxo.wrapEvent))
    for
      utxoState <- state.get
      utxo <- stored.readAt(utxoState.utxo.utxo, b.allInputs(txBody))
      _ <- test(
        validateFailedBabbageScripts[E, TxLevel.Top](tx, scriptsProvided, scriptHashesNeeded)(using
          t,
          top
        )
      )
      _ <- test(
        babbageMissingScripts(
          pp,
          scriptHashesNeeded,
          BabbageUTxO.getReferenceScripts(utxo, inputs)(using b.outputsOf).keySet,
          t.witsOf.scriptTxWits(wits).keySet
        )
      )
      _ <- test(
        AlonzoUtxow.missingRequiredDatums[E, TxLevel.Top](scriptsProvided, utxo, tx)(using
          t,
          top,
          u,
          u.txOf.bodyOf.top
        )
      )
      _ <- test(
        AlonzoUtxow.hasExactSetOfRedeemers[E, TxLevel.Top](
          tx,
          scriptsProvided,
          needed(scriptsNeeded)
        )(using t, top, sc)
      )
      _ <- onSignal(
        checked(ShelleyUtxow.validateVerifiedWits[E, TxLevel.Top](tx, verdicts)(using t, top))
      )
      _ <- test(
        ShelleyUtxow
          .validateNeededWitnesses[E, TxLevel.Top](witsKeyHashes, env.certState, utxo, txBody)(using
            e,
            e.txOf.bodyOf.top
          )
      )
      _ <- onSignal(
        checked(ShelleyUtxow.validateMetadata[E, TxLevel.Top](decoder, pp, stAnnTx)(using t, top))
      )
      _ <- onSignal(checked(validateScriptsWellFormed[E](decoder, pp, stAnnTx)))
      _ <- test(
        AlonzoUtxow.checkScriptIntegrityHash[E, TxLevel.Top](
          tx,
          pp,
          ScriptIntegrity.mkScriptIntegrityWith[E, TxLevel.Top](context.languageViews)(
            pp,
            tx,
            u.plutusLanguagesUsedStAnnTx[TxLevel.Top](stAnnTx)(using u.txOf.bodyOf.top)
          )(using t, pa, w, top)
        )(using t, summon[EraPParams[E]], era, top)
      )
      _ <- judge.nest(utxoRule.utxoTransition(env, stAnnTx, context))
    yield ()

/** Conway's functions of UTXOW (`eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Utxow.hs`,
  * cardano-ledger f649f975): the injections of the earlier eras' failures into its own.
  */
object ConwayUtxow:
  /** `babbageToConwayUtxowPredFailure` (`Conway/Rules/Utxow.hs:278-287`, cardano-ledger f649f975).
    */
  def babbageToConwayUtxowPredFailure[E <: EraTag](
      failure: BabbageUtxowPredFailure[E]
  )(using void: MirSigners[E] =:= Nothing): ConwayUtxowPredFailure[E] = failure match
    case BabbageUtxowPredFailure.AlonzoInBabbageUtxowPredFailure(x) =>
      alonzoToConwayUtxowPredFailure(x)
    case BabbageUtxowPredFailure.UtxoFailure(x) => ConwayUtxowPredFailure.UtxoFailure(x)
    case BabbageUtxowPredFailure.MalformedScriptWitnesses(xs) =>
      ConwayUtxowPredFailure.MalformedScriptWitnesses(xs)
    case BabbageUtxowPredFailure.MalformedReferenceScripts(xs) =>
      ConwayUtxowPredFailure.MalformedReferenceScripts(xs)
    case BabbageUtxowPredFailure.ScriptIntegrityHashMismatch(x, y) =>
      ConwayUtxowPredFailure.ScriptIntegrityHashMismatch(x, y)

  /** `alonzoToConwayUtxowPredFailure` (`Conway/Rules/Utxow.hs:289-301`, cardano-ledger f649f975).
    */
  def alonzoToConwayUtxowPredFailure[E <: EraTag](
      failure: AlonzoUtxowPredFailure[E]
  )(using void: MirSigners[E] =:= Nothing): ConwayUtxowPredFailure[E] = failure match
    case AlonzoUtxowPredFailure.ShelleyInAlonzoUtxowPredFailure(f) =>
      shelleyToConwayUtxowPredFailure(f)
    case AlonzoUtxowPredFailure.MissingRedeemers(rs) => ConwayUtxowPredFailure.MissingRedeemers(rs)
    case AlonzoUtxowPredFailure.MissingRequiredDatums(mds, rds) =>
      ConwayUtxowPredFailure.MissingRequiredDatums(mds, rds)
    case AlonzoUtxowPredFailure.NotAllowedSupplementalDatums(uds, ads) =>
      ConwayUtxowPredFailure.NotAllowedSupplementalDatums(uds, ads)
    case AlonzoUtxowPredFailure.PPViewHashesDontMatch(m) =>
      ConwayUtxowPredFailure.PPViewHashesDontMatch(m)
    case AlonzoUtxowPredFailure.UnspendableUTxONoDatumHash(ins) =>
      ConwayUtxowPredFailure.UnspendableUTxONoDatumHash(ins)
    case AlonzoUtxowPredFailure.ExtraRedeemers(xs) => ConwayUtxowPredFailure.ExtraRedeemers(xs)
    case AlonzoUtxowPredFailure.ScriptIntegrityHashMismatch(x, y) =>
      ConwayUtxowPredFailure.ScriptIntegrityHashMismatch(x, y)

  /** `shelleyToConwayUtxowPredFailure` (`Conway/Rules/Utxow.hs:303-316`, cardano-ledger f649f975):
    * the MIR quorum's failure, which the reference calls impossible in Conway (`error`), has no
    * value where the era has no MIR certificates ([[MirSigners]]), which `void` witnesses.
    */
  def shelleyToConwayUtxowPredFailure[E <: EraTag](failure: ShelleyUtxowPredFailure[E])(using
      void: MirSigners[E] =:= Nothing
  ): ConwayUtxowPredFailure[E] = failure match
    case ShelleyUtxowPredFailure.InvalidWitnessesUTXOW(xs) =>
      ConwayUtxowPredFailure.InvalidWitnessesUTXOW(xs)
    case ShelleyUtxowPredFailure.MissingVKeyWitnessesUTXOW(xs) =>
      ConwayUtxowPredFailure.MissingVKeyWitnessesUTXOW(xs)
    case ShelleyUtxowPredFailure.MissingScriptWitnessesUTXOW(xs) =>
      ConwayUtxowPredFailure.MissingScriptWitnessesUTXOW(xs)
    case ShelleyUtxowPredFailure.ScriptWitnessNotValidatingUTXOW(xs) =>
      ConwayUtxowPredFailure.ScriptWitnessNotValidatingUTXOW(xs)
    case ShelleyUtxowPredFailure.UtxoFailure(x) => ConwayUtxowPredFailure.UtxoFailure(x)
    case ShelleyUtxowPredFailure.MIRInsufficientGenesisSigsUTXOW(xs) => void(xs)
    case ShelleyUtxowPredFailure.MissingTxBodyMetadataHash(x) =>
      ConwayUtxowPredFailure.MissingTxBodyMetadataHash(x)
    case ShelleyUtxowPredFailure.MissingTxMetadata(x) => ConwayUtxowPredFailure.MissingTxMetadata(x)
    case ShelleyUtxowPredFailure.ConflictingMetadataHash(mm) =>
      ConwayUtxowPredFailure.ConflictingMetadataHash(mm)
    case ShelleyUtxowPredFailure.InvalidMetadata() => ConwayUtxowPredFailure.InvalidMetadata()
    case ShelleyUtxowPredFailure.ExtraneousScriptWitnessesUTXOW(xs) =>
      ConwayUtxowPredFailure.ExtraneousScriptWitnessesUTXOW(xs)

/** `EraRule "UTXOW" era` as LEDGER runs it (`trans @(EraRule "UTXOW" era)`,
  * `Alonzo/Rules/Ledger.hs:132-138`, cardano-ledger f649f975, the same at 9df9f98c, `:135-141`):
  * the UTXOW transition of era `E`, for a LEDGER written once over the eras that run it (Alonzo's,
  * which Babbage's runs too, [[AlonzoLedger.ledgerTransition]]). What one era's UTXOW alone reads
  * is given where the rule is made: its UTXO ([[UtxoRule]]), `Globals`, the store and the defects.
  * What LEDGER embeds UTXOW through is given by LEDGER at the call (`Embed (EraRule "UTXOW" era)
  * (LEDGER era)`): the UTxO state, the judgment of UTXOW's failures and the record of its events,
  * each wrapped in LEDGER's.
  */
trait UtxowRule[F[_], E <: EraTag]:
  def utxowTransition(
      env: UtxoEnv[E],
      stAnnTx: StAnnTx[TxLevel.Top, E],
      context: UtxoContext[E],
      verdicts: Verdicts,
      decoder: ScriptDecoder[Id]
  )(using
      state: Stateful[F, UTxOState[E]],
      judge: Judge[F, UtxowPredFailure[E]],
      events: Tell[F, Chain[UtxowEvent[E]]]
  ): F[Unit]

object UtxowRule:
  /** `type instance EraRule "UTXOW" AlonzoEra = UTXOW AlonzoEra` (`Alonzo/Era.hs:71`,
    * cardano-ledger f649f975): Alonzo's UTXOW ([[AlonzoUtxow.alonzoStyleWitness]]) with Alonzo's
    * UTXO.
    */
  given alonzoEra[F[_]: Monad](using
      Ask[F, Globals],
      UtxoRule[F, Alonzo],
      Raise[F, LedgerDefect],
      StoredOutputs[F, Alonzo]
  ): UtxowRule[F, Alonzo] = new UtxowRule[F, Alonzo]:
    override def utxowTransition(
        env: UtxoEnv[Alonzo],
        stAnnTx: StAnnTx[TxLevel.Top, Alonzo],
        context: UtxoContext[Alonzo],
        verdicts: Verdicts,
        decoder: ScriptDecoder[Id]
    )(using
        state: Stateful[F, UTxOState[Alonzo]],
        judge: Judge[F, UtxowPredFailure[Alonzo]],
        events: Tell[F, Chain[UtxowEvent[Alonzo]]]
    ): F[Unit] =
      AlonzoUtxow.alonzoStyleWitness[F, Alonzo](env, stAnnTx, context, verdicts, decoder)

  /** `type instance EraRule "UTXOW" BabbageEra = UTXOW BabbageEra` (`Babbage/Era.hs:68`,
    * cardano-ledger f649f975): Babbage's UTXOW ([[BabbageUtxow.utxowTransition]]) with Babbage's
    * UTXO.
    */
  given babbageEra[F[_]: Monad](using
      Ask[F, Globals],
      UtxoRule[F, Babbage],
      Raise[F, LedgerDefect],
      StoredOutputs[F, Babbage]
  ): UtxowRule[F, Babbage] = new UtxowRule[F, Babbage]:
    override def utxowTransition(
        env: UtxoEnv[Babbage],
        stAnnTx: StAnnTx[TxLevel.Top, Babbage],
        context: UtxoContext[Babbage],
        verdicts: Verdicts,
        decoder: ScriptDecoder[Id]
    )(using
        state: Stateful[F, UTxOState[Babbage]],
        judge: Judge[F, UtxowPredFailure[Babbage]],
        events: Tell[F, Chain[UtxowEvent[Babbage]]]
    ): F[Unit] = BabbageUtxow.utxowTransition[F](env, stAnnTx, context, verdicts, decoder)

  /** The UTXOW of an era whose UTXOW is Shelley's ([[ShelleyUtxow.transitionRulesUTXOW]]) with the
    * era's UTXO.
    */
  private def shelleyStyle[F[_]: Monad, E <: EraTag](using
      e: EraUTxO[E],
      c: EraCertState[E],
      p: EraPParams[E],
      tc: ShelleyEraTxCertToBabbage[E],
      needed: ScriptsNeeded[E] =:= ShelleyScriptsNeeded[E],
      signers: Set[Bytes] =:= MirSigners[E],
      shelleyW: InjectUtxowFailure[ShelleyUtxowPredFailure[E], E],
      embedUtxo: EmbedUtxoInUtxow[E],
      utxoRule: UtxoRule[F, E],
      ask: Ask[F, Globals],
      defect: Raise[F, LedgerDefect],
      stored: StoredOutputs[F, E]
  ): UtxowRule[F, E] = new UtxowRule[F, E]:
    override def utxowTransition(
        env: UtxoEnv[E],
        stAnnTx: StAnnTx[TxLevel.Top, E],
        context: UtxoContext[E],
        verdicts: Verdicts,
        decoder: ScriptDecoder[Id]
    )(using
        state: Stateful[F, UTxOState[E]],
        judge: Judge[F, UtxowPredFailure[E]],
        events: Tell[F, Chain[UtxowEvent[E]]]
    ): F[Unit] =
      ShelleyUtxow.transitionRulesUTXOW[F, E](env, stAnnTx, context, verdicts, decoder)

  /** `type instance EraRule "UTXOW" ShelleyEra = UTXOW ShelleyEra` (`Shelley/Era.hs:229`,
    * cardano-ledger f649f975): Shelley's UTXOW with Shelley's UTXO.
    */
  given shelleyEra[F[_]: Monad](using
      Ask[F, Globals],
      UtxoRule[F, Shelley],
      Raise[F, LedgerDefect],
      StoredOutputs[F, Shelley]
  ): UtxowRule[F, Shelley] = shelleyStyle[F, Shelley]

  /** `type instance EraRule "UTXOW" AllegraEra = UTXOW AllegraEra` (`Allegra/Era.hs:97`,
    * cardano-ledger f649f975): Shelley's UTXOW with Allegra's UTXO.
    */
  given allegraEra[F[_]: Monad](using
      Ask[F, Globals],
      UtxoRule[F, Allegra],
      Raise[F, LedgerDefect],
      StoredOutputs[F, Allegra]
  ): UtxowRule[F, Allegra] = shelleyStyle[F, Allegra]

  /** `type instance EraRule "UTXOW" MaryEra = Allegra.UTXOW MaryEra` (`Mary/Era.hs:73`,
    * cardano-ledger f649f975): Shelley's UTXOW with Allegra's UTXO at Mary.
    */
  given maryEra[F[_]: Monad](using
      Ask[F, Globals],
      UtxoRule[F, Mary],
      Raise[F, LedgerDefect],
      StoredOutputs[F, Mary]
  ): UtxowRule[F, Mary] = shelleyStyle[F, Mary]
