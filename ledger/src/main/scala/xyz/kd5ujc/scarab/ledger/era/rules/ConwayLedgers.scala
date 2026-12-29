// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.rules

import cats.{Id, Monad}
import cats.data.Chain
import cats.mtl.{Ask, Raise, Stateful, Tell}
import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.{LedgerDefect, TranslationError, Verdicts}
import xyz.kd5ujc.scarab.ledger.era.*
import xyz.kd5ujc.scarab.ledger.era.conway.ConwayUTxO
import xyz.kd5ujc.scarab.ledger.rules.{Globals, Judge, Sts, Test}
import xyz.kd5ujc.scarab.ledger.state.{Conway, EraTag, LedgerState, TxIx}
import xyz.kd5ujc.scarab.plutus.{ExUnits, ScriptDecoder, ScriptEvaluator}
import xyz.kd5ujc.scarab.protocol.ReferenceBuild

/** Where Conway's rules hold a block to the parameters' limits of execution units and reference
  * scripts, by the reference build.
  *
  * Up to 11.2 and in the Leios build's rules here, BBODY checks them, the reference scripts before
  * LEDGERS and the units after it ([[ConwayBbody.conwayBbodyTransition]],
  * [[AlonzoBbody.alonzoBbodyTransition]]); 12.0's LEDGERS checks both after each transaction and
  * stops at the first that fails ([[ConwayLedgers.ledgersTransition]]; `Conway/Rules/Ledgers.hs:
  * 205-262`, cardano-ledger 89d02d31, commits 84ffad3686 and 24a556573b). cardano-ledger 8261c3ff
  * (rc-2026w51) checks them in LEDGERS too; the Leios build here does not follow it in this yet,
  * which only its network's Conway blocks, those before its Dijkstra era, could show.
  */
enum ConwayBlockLimits derives CanEqual:
  case InBbody, InLedgers

object ConwayBlockLimits:
  /** The rule of the build `build`. */
  def of(build: ReferenceBuild): ConwayBlockLimits = build match
    case ReferenceBuild.Release11_1 | ReferenceBuild.Release11_2 | ReferenceBuild.Leios => InBbody
    case ReferenceBuild.Release12_0                                                     => InLedgers

/** Conway's own LEDGERS (`Conway/Rules/Ledgers.hs`), which Dijkstra runs in every build with
  * Dijkstra blocks ([[DijkstraLedgers]]) and Conway from 12.0 ([[ConwayBlockLimits]]).
  */
object ConwayLedgers:
  /** What LEDGERS threads from one transaction to the next (`foldM`, `Conway/Rules/Ledgers.hs:
    * 212-233`, cardano-ledger cf400247; `:220-243` at 89d02d31): the cache the last annotation left
    * (`cacheStAnnTxG`), and the block's limits so far (`ConwayBlockBodyLimits`, which LEDGER adds
    * each transaction's to, `Dijkstra/Rules/Ledger.hs:494-501`; `Conway/Rules/Ledger.hs:458-467` at
    * 89d02d31): its execution units (`exUnitsStAnnTx`, `getTotalExUnits` of the transaction) and
    * its reference scripts (`refScriptsSizeStAnnTx`, against the UTxO set it is annotated against).
    * The transactions' bytes, the third limit, LEDGERS does not check.
    */
  private final case class Threaded[E <: EraTag](
      cache: StAnnTxCache[E],
      exUnits: ExUnits,
      refScriptsSize: Long
  )

  /** Conway's `ledgersTransition` (`Conway/Rules/Ledgers.hs:193-234`, cardano-ledger cf400247;
    * e2fc929733, e818d77ecb, 84ffad3686 and 24a556573b; `:205-243` at 89d02d31): each transaction,
    * in order, with its index, only while nothing failed so far in the judgment
    * (`whenFailureFreeDefault`: LEDGERS stops at the first failing transaction, and at a failure
    * its caller recorded before it, which BBODY's checks before LEDGERS are), as
    * [[ShelleyLedgers.ledgersFold]] folds it:
    *   - annotated by the era's `mkStAnnTx` (`annotate`) against the UTxO set the rule then judges
    *     it on and the cache the annotation before left, the first's empty (`emptyCache`), and
    *     judged by the era's LEDGER (`ledger`) with its index;
    *   - then the block's limits so far ([[Threaded]]), this transaction's added, against the
    *     parameters: the execution units within `maxBlockExUnits`, point-wise (`TooManyExUnits`,
    *     `Alonzo.validateExUnits`, `Alonzo/Rules/Bbody.hs:148-160`), and the reference scripts
    *     within `maxRefScriptSizePerBlock`, compared as the reference's 64-bit `Int`
    *     (`BodyRefScriptsSizeTooBig`, `validateBodyRefScriptsSizeTooBig`, `:247-259`; `:250-262` at
    *     89d02d31), each recorded as LEDGERS's own failure (`validateTrans`), after LEDGER's
    *     failures of the transaction, if any. The size of a transaction's reference scripts is
    *     `refScriptsSize`, the era's.
    */
  def ledgersFold[F[_]: Monad, E <: EraTag](
      env: LedgersEnv[E],
      txs: Vector[Tx[TxLevel.Top, E]],
      emptyCache: StAnnTxCache[E]
  )(annotate: (UTxO[E], StAnnTxCache[E], Tx[TxLevel.Top, E]) => StAnnTx[TxLevel.Top, E])(
      refScriptsSize: (UTxO[E], Tx[TxLevel.Top, E]) => Long
  )(ledger: (LedgerEnv[E], StAnnTx[TxLevel.Top, E]) => F[Unit])(using
      t: AlonzoEraTx[E],
      p: ConwayEraPParams[E],
      own: ConwayLedgersPredFailure[E] <:< LedgersPredFailure[E],
      state: Stateful[F, LedgerState[E]],
      judge: Judge[F, LedgersPredFailure[E]],
      stored: StoredOutputs[F, E]
  ): F[Unit] =
    given top: t.bodyOf.Level[TxLevel.Top] = t.bodyOf.top
    val pp = env.ledgersPp
    val maxBlockExUnits = AlonzoEraPParams.ppMaxBlockExUnitsL[E].get(pp).units
    val maxRefScriptSizePerBlock = p.ppMaxRefScriptSizePerBlockG.get(pp).value.toLong
    def test(check: Test[ConwayLedgersPredFailure[E]]): F[Unit] =
      Sts.runTest[F, LedgersPredFailure[E]](check.leftMap(_.map(own)))
    TxIx
      .enumerate(txs)
      .foldLeftM(Threaded[E](emptyCache, ExUnits.zero, 0L)) { case (threaded, (tx, ix)) =>
        // skip the remaining transactions once one has failed
        Sts.whenFailureFreeDefault[F, LedgersPredFailure[E], Threaded[E]](threaded)(
          for
            current <- state.get
            txBody = t.body[TxLevel.Top](tx)
            utxo <- stored.readAt(current.utxo.utxo.utxo, t.bodyOf.allInputs(txBody))
            stAnnTx = annotate(utxo, threaded.cache, tx)
            _ <- judge.nest(
              ledger(
                LedgerEnv[E](
                  env.ledgersSlotNo,
                  Some(env.ledgersEpochNo),
                  ix,
                  pp,
                  env.ledgersAccount
                ),
                stAnnTx
              )
            )
            exUnits = threaded.exUnits + t.getTotalExUnits[TxLevel.Top](tx)
            size = threaded.refScriptsSize + refScriptsSize(utxo, tx)
            _ <- test(
              Test.failureUnless(
                exUnits.fits(maxBlockExUnits),
                new ConwayLedgersPredFailure.TooManyExUnits[E](Mismatch(exUnits, maxBlockExUnits))
              )
            )
            _ <- test(
              Test.failureUnless(
                size <= maxRefScriptSizePerBlock,
                new ConwayLedgersPredFailure.BodyRefScriptsSizeTooBig[E](
                  Mismatch(size, maxRefScriptSizePerBlock)
                )
              )
            )
          yield Threaded[E](t.cacheStAnnTx[TxLevel.Top](stAnnTx), exUnits, size)
        )
      }
      .void

  /** LEDGERS at Conway in 12.0 (`EraRule "LEDGERS" ConwayEra = LEDGERS ConwayEra`,
    * [[ledgersFold]]): each transaction annotated as [[ShelleyLedgers.ledgersTransition]] annotates
    * it, taking the contexts made `ahead` of the rules where they are its collection (#1499), and
    * judged by Conway's LEDGER, its failures and events embedded
    * ([[EmbedLedgerInLedgers.conwayOwn]]); its reference scripts are those of its inputs and
    * reference inputs in the UTxO set as the transactions before it left it, at every protocol
    * version (`mkStAnnTx`, `txNonDistinctRefScriptsSize`, `Conway.hs:53-55`, cardano-ledger
    * 89d02d31).
    */
  def ledgersTransition[F[_]: Monad](
      env: LedgersEnv[Conway],
      txs: Vector[Tx[TxLevel.Top, Conway]],
      context: UtxoContext[Conway],
      verdicts: Verdicts,
      decoder: ScriptDecoder[Id],
      slotToPOSIXTime: BigInt => Either[TranslationError, BigInt],
      ahead: ContextsAhead[Conway] = ContextsAhead.none[Conway]
  )(using
      ask: Ask[F, Globals],
      state: Stateful[F, LedgerState[Conway]],
      judge: Judge[F, LedgersPredFailure[Conway]],
      events: Tell[F, Chain[LedgersEvent[Conway]]],
      evaluator: ScriptEvaluator[F],
      unavailable: Raise[F, ScriptVerdictUnavailable],
      deferral: Phase2Deferral[F, Conway],
      stateDefect: Raise[F, UtxoStateDefect],
      defect: Raise[F, LedgerDefect],
      govDefect: Raise[F, GovDefect],
      proposals: Stateful[F, Proposals[Conway]],
      stored: StoredOutputs[F, Conway]
  ): F[Unit] =
    val embed = EmbedLedgerInLedgers.conwayOwn
    val t = EraTx.conway
    given t.bodyOf.Level[TxLevel.Top] = t.bodyOf.top
    given Judge[F, LedgerPredFailure[Conway]] = judge.contramap(embed.wrapFailed)
    given Tell[F, Chain[LedgerEvent[Conway]]] = told(events)(embed.wrapEvent)
    ledgersFold[F, Conway](env, txs, Map.empty[Bytes, SupportedPlutusRunnable[Conway]])(
      (utxo, cache, tx) =>
        AlonzoStAnnTx
          .mkAlonzoStAnnTx[Conway](slotToPOSIXTime, env.ledgersPp, utxo, cache, tx, ahead)
    )((utxo, tx) => ConwayUTxO.txNonDistinctRefScriptsSize[Conway, TxLevel.Top](utxo, tx))(
      (ledgerEnv, stAnnTx) =>
        ConwayLedger
          .conwayLedgerTransition[F, Conway](ledgerEnv, stAnnTx, context, verdicts, decoder)
    )
