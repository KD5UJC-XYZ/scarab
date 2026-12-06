// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.state.{EraTag, ShelleyBasedEra}
import xyz.kd5ujc.scarab.plutus.EvalRequest

/** What the era rules share with the transaction checks the flat rules ran before Conway: the
  * phase-2 verdict ([[phase2]], [[checkedPhase2]]), the size of a multi-asset value
  * ([[valueWords]]), the scripts a transaction provides ([[providedScripts]]) and needs
  * ([[scriptsNeeded]], [[redeemersNeeded]]). (The flat predicates of UTXO and UTXOW that used to be
  * here were removed with the flat transaction rules, #85: the era rules' are
  * `era.rules.ShelleyUtxow`, `AlonzoUtxow`, `BabbageUtxow` and the eras' UTXO.)
  */
object TxChecks:
  import TxEnv.Result
  type Env = TxEnv

  /** The block's `is_valid` flag must equal the outcome of evaluating every Plutus script
    * (`expectScriptsToPass`, `babbageEvalScriptsTxInvalid`, `Babbage/Rules/Utxos.hs:132-220`,
    * cardano-ledger f649f975): the contexts are collected (`CollectErrors`), then the scripts
    * evaluated; a transaction flagged invalid with no script to fail passes unexpectedly. Reads of
    * the state: the parameters and the counters it adds to. UTXOS is a rule of the eras from
    * Alonzo, and its callers are those eras' rules: it runs whatever the protocol version
    * (`Alonzo/Rules/Utxos.hs:159-216`).
    *
    * @param spent
    *   the outputs of the inputs the UTxO set holds, by input
    * @param references
    *   the outputs of the reference inputs the UTxO set holds, by input
    * @param evaluate
    *   whether the scripts are evaluated: they are not once the judgment has a failure
    *   (`whenFailureFree`, `Alonzo/Rules/Utxos.hs:180-182`) nor when the transaction is applied
    *   again (`when2Phase`, [[TxEnv.Validation]]), and then only their contexts are collected
    *   (`CollectErrors`)
    * @tparam E
    *   the era of the rule, whose scripts needed and script contexts are collected
    *   ([[Phase2.collect]])
    */
  private[ledger] def phase2[E <: EraTag](
      pp: ProtocolParams,
      plutus: PlutusStats,
      tx: Tx,
      env: Env,
      scripts: Map[Bytes, Script],
      spent: Map[TxIn, TxOut],
      references: Map[TxIn, TxOut],
      evaluate: Boolean
  )(using ShelleyBasedEra[E]): Result[PlutusStats] =
    val body = tx.body
    val plutusPurposes = redeemersNeeded(scriptsNeeded[E](body, spent), scripts)
    val stats =
      if plutusPurposes.isEmpty && body.scriptDataHash.isEmpty then plutus
      else plutus.copy(integrityChecked = plutus.integrityChecked + 1)
    if plutusPurposes.isEmpty then
      // no script: the evaluation of none passes (`Passes []`)
      if tx.isValid || !evaluate then Right(stats)
      else checkedPhase2(stats, tx, Right(Phase2.Outcome.Passed(Phase2.Report(Vector.empty))))
    else
      val posix = env.clock.toRight(TranslationError.NoEraHistory).map(c => c.posix)
      // the collection made ahead of the rules where it is this one, else the rules' own (#1499)
      def collected: Phase2.Collected[Vector[(Redeemer, EvalRequest)]] =
        Phase2.collected[E](
          Phase2.Inputs(summon[ShelleyBasedEra[E]], tx, pp, scripts, spent, references),
          slot => posix.flatMap(_(slot)),
          env.ahead
        )
      env.preparation match
        case Some(recording) if env.validation == TxEnv.Validation.All =>
          val requests = collected
          recording.append(
            Phase2.job(env.txIndex, tx, pp, env.slot, spent, references, env.clock, requests)
          )
          requests.fold(errors => checkedPhase2(stats, tx, Left(errors)), _ => Right(stats))
        case _ if !evaluate =>
          collected.fold(errors => checkedPhase2(stats, tx, Left(errors)), _ => Right(stats))
        case _ =>
          // `Phase2.evaluate`: the collection, then its scripts run
          val outcome = collected.map(Phase2.run(_, env.evaluator))
          env.observer.foreach(
            _(Phase2.Observation(tx, pp, env.slot, spent, references, env.clock, outcome))
          )
          checkedPhase2(stats, tx, outcome)

  /** The ordered phase-2 verdict check, also used when a prepared block lands its worker values. */
  private[ledger] def checkedPhase2(
      stats: PlutusStats,
      tx: Tx,
      outcome: Phase2.Collected[Phase2.Outcome]
  ): Result[PlutusStats] =
    val id = tx.body.id
    outcome.left
      .map(e =>
        LedgerFailure.Rejected(
          id,
          PredicateFailure.utxo(UtxoFailure.Utxos(UtxosFailure.CollectErrors(e)))
        )
      )
      .flatMap {
        case Phase2.Outcome.Unavailable(_, redeemer, reason) =>
          Left(LedgerFailure.Unavailable(id, ScriptLocation.Phase2(redeemer), reason))
        case Phase2.Outcome.Passed(report) =>
          if tx.isValid then
            Right(
              stats.copy(succeeded = stats.succeeded + 1, scripts = stats.scripts + report.scripts)
            )
          else
            Left(
              LedgerFailure.Rejected(
                id,
                PredicateFailure.utxo(
                  UtxoFailure.Utxos(UtxosFailure.ValidationTagMismatch(false, None))
                )
              )
            )
        case Phase2.Outcome.Failed(report, failures) =>
          if !tx.isValid then
            Right(stats.copy(failed = stats.failed + 1, scripts = stats.scripts + report.scripts))
          else
            Left(
              LedgerFailure.Rejected(
                id,
                PredicateFailure.utxo(
                  UtxoFailure.Utxos(
                    UtxosFailure.ValidationTagMismatch(
                      true,
                      Some(
                        failures.toVector
                          .map(f => PlutusFailure(f.reason, Bytes.empty, Some(f.request)))
                      )
                    )
                  )
                )
              )
            )
      }

  // ---------------------------------------------------------------------------------------------
  // UTXO

  /** `size` of a multi-asset `MaryValue` in 8-byte words (`Mary/Value.hs:225-244`, 264-282 and
    * `representationSize` at 714-728, cardano-ledger f649f975): `repOverhead` (4 + 1 ada word + 1
    * for the asset count) plus the packed representation, which stores 12 bytes per (policy, name)
    * triple, one 28-byte policy id per distinct policy and the bytes of every distinct asset name.
    * An ada-only value counts 2 words (the Alonzo entry size; Mary bypasses it). `Val` 's `size` of
    * a [[xyz.kd5ujc.scarab.ledger.era.MultiAssetValue]] is this.
    */
  private[ledger] def valueWords(value: Value): BigInt =
    if value.assets.isEmpty then BigInt(2)
    else
      val names = value.assets.valuesIterator.flatMap(_.keysIterator).toSet
      representationWords(
        triples = value.assets.valuesIterator.map(_.size.toLong).sum,
        policies = value.assets.size.toLong,
        nameBytes = names.iterator.map(_.size.toLong).sum
      )

  /** The words of a multi-asset value's packed representation and its overhead, from its counts:
    * `roundupBytesToWords (representationSize xs) + repOverhead` (`Mary/Value.hs:239-244,264-282`,
    * `representationSize` at 714-728, cardano-ledger f649f975), 12 bytes per triple, 28 per policy
    * and the bytes of the distinct names, rounded up to words, and 6 more.
    *
    * The reference counts in its 64-bit `Int`; here the count is exact (ARI-1). Each count is a
    * `Long`, a sum of at most `Int.MaxValue` sizes of at most `Int.MaxValue` each, which cannot
    * overflow, and the bytes and words are a `BigInt`. The reference's `Int` wraps from 2^63 - 7
    * bytes (`roundupBytesToWords` adds 7 first); a decoded value's representation is at most 65,535
    * bytes, so the two agree on every value a decoded output can hold.
    */
  private[ledger] def representationWords(triples: Long, policies: Long, nameBytes: Long): BigInt =
    val bytes = BigInt(triples) * 12 + BigInt(policies) * 28 + BigInt(nameBytes)
    BigInt(6) + (bytes + 7) / 8

  // ---------------------------------------------------------------------------------------------
  // UTXOW

  /** Scripts the transaction can use: its witnesses and the reference scripts of spent and
    * reference outputs (Babbage).
    */
  private[ledger] def providedScripts(wits: Witnesses, outs: Vector[TxOut]): Map[Bytes, Script] =
    outs.flatMap(_.scriptRef).map(s => s.hash -> s).toMap ++ wits.scriptsByHash

  /** The purposes of the transaction that need a script, each with the script's hash, as the era
    * `E` 's `getScriptsNeeded` lists them (`AlonzoScriptsNeeded`, `Alonzo/UTxO.hs:102-103`,
    * cardano-ledger f649f975; [[Purpose.collection]]): spending, withdrawing, certifying, minting,
    * voting, proposing, a certificate that occurs again before Conway with the index of its first
    * occurrence. UTXOW's scripts needed (`getAlonzoScriptsHashesNeeded`, `Alonzo/UTxO.hs:241-242`),
    * the redeemers it asks for ([[redeemersNeeded]]) and the scripts UTXOS collects
    * ([[Phase2.collect]]) all come from it.
    *
    * @param spent
    *   the outputs of the inputs the UTxO set holds, by input: an input it does not hold needs no
    *   script (`getSpendingScriptsNeeded`, `Alonzo/UTxO.hs:370-383`)
    */
  private[ledger] def scriptsNeeded[E <: EraTag](
      body: TxBody,
      spent: Map[TxIn, TxOut]
  )(using era: ShelleyBasedEra[E]): Vector[(Purpose, Bytes)] =
    Purpose.collection(body, spent, era).flatMap(p => p.scriptHash.map(p -> _))

  /** The purposes of `needed` whose script the transaction provides and is a Plutus script, in the
    * order of `needed`: the ones that take a redeemer (`redeemersNeeded` of
    * `hasExactSetOfRedeemers`, `Alonzo/Rules/Utxow.hs:247-252`, cardano-ledger f649f975) and whose
    * scripts UTXOS runs (`resolveNeededPlutusScriptsWithPurpose`, `Alonzo/UTxO.hs`).
    */
  private[ledger] def redeemersNeeded(
      needed: Vector[(Purpose, Bytes)],
      scripts: Map[Bytes, Script]
  ): Vector[(Purpose, Bytes)] =
    needed.filter((_, h) => scripts.get(h).exists(_.kind.isPlutus))

/** Reference scripts: the limits of Conway's reference-script sizes. */
object RefScripts:
  val MaxRefScriptSizePerTx: Int = 200 * 1024

  /** Maximum total size of the reference scripts of one block. */
  val MaxRefScriptSizePerBlock: Int = 1024 * 1024
