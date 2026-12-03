// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.rules

import cats.{Applicative, Functor, Id, Monad}
import cats.data.Chain
import cats.mtl.{Ask, Raise, Stateful, Tell}
import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor}
import xyz.kd5ujc.scarab.ledger.{CborRead, LedgerDefect, TranslationError, TxEnv, Verdicts}
import xyz.kd5ujc.scarab.ledger.era.*
import xyz.kd5ujc.scarab.ledger.era.dijkstra.{DijkstraTx, EbReferences, EndorserBlock}
import xyz.kd5ujc.scarab.ledger.rules.{Globals, Judge}
import xyz.kd5ujc.scarab.ledger.state.{
  ChainAccountState,
  Dijkstra,
  LedgerState,
  SlotNo,
  TxIx,
  Word64
}
import xyz.kd5ujc.scarab.plutus.{ScriptDecoder, ScriptEvaluator}
import xyz.kd5ujc.scarab.protocol.{EbHash, LeiosTxHash}

// The application of a certified endorser block's closure as the Leios testnet's build makes it
// (ouroboros-consensus 2416493b, `ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/
// Shelley/Ledger/Leios.hs:167-252`, through `resolveAndApplyLeiosClosure`,
// `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/LedgerDB/Forker.hs:
// 1066-1104`): the closure's transactions decoded as an endorser block holds them, then each applied
// to the state before the certifying block by Dijkstra's LEDGER with no predicate checked
// (`ValidateNone`), at the slot of that state's tip.

/** Why a certified endorser block's closure cannot be applied: `LeiosClosureError`
  * (`LeiosDemoTypes.hs:1828-1835`, ouroboros-consensus 2416493b). The reference meets either with
  * `error` in `resolveAndApplyLeiosClosure` (`Forker.hs:1084-1087`) and in `resolveLeiosBlock`
  * (`:1048-1052`): a defect of the node's own, never a refusal of the block, since chain selection
  * applies a certifying block only once its endorser block's closure is in the store
  * (`isUnacquiredCertRB`, `ChainSel.hs:1778-1805`). Whoever applies the closure stops the node on
  * it.
  */
enum LeiosClosureDefect:
  /** `LeiosClosureMissing`: the store holds no complete closure for the endorser block. */
  case Missing(eb: EbHash)

  /** `LeiosClosureTxUndecodable`: a stored transaction does not decode as an endorser block's
    * transaction, which the reference renders as text and the node keeps typed.
    */
  case TxUndecodable(eb: EbHash, tx: LeiosTxHash, cause: EraTxError)

  /** The store holds no references of the endorser block (`ResolveEndorserBlock`, which "must
    * exist", ouroboros-consensus e22007791 `Storage/LedgerDB/Forker.hs:639-644`).
    */
  case ReferencesMissing(eb: EbHash)

  /** The stored references do not decode (`UndecodableEndorserBlock`, thrown as
    * `ExnCannotApplyEndorserBlock`, `Forker.hs:646-650`, ouroboros-consensus e22007791).
    */
  case ReferencesUndecodable(eb: EbHash, cause: xyz.kd5ujc.scarab.ledger.LedgerDecodeError)

  /** The references are not the ones announced, or the endorser block was applied before: what
    * `applyEndorserBlockNoValidation` throws (`InvalidEndorserBlockReferences`,
    * `Dijkstra/Block.hs:139-175`, cardano-ledger 2db03976).
    */
  case InvalidReferences(cause: InvalidEndorserBlockReferences)

  /** An announcement in the ledger state of an era without endorser blocks, which only Dijkstra's
    * BBODY records (`NotSupportedApplyEndorserBlock`, ouroboros-consensus e22007791
    * `Shelley/Leios.hs:74-77`): no state holds one.
    */
  case NotSupported(eb: EbHash)

object LeiosClosureDefect:
  given CanEqual[LeiosClosureDefect, LeiosClosureDefect] = CanEqual.derived

/** The application of an endorser block's closure (`ResolveLeiosBlock (ShelleyBlock (Praos2 c)
  * DijkstraEra)`, `Leios.hs:150-252`, ouroboros-consensus 2416493b).
  */
object DijkstraClosure:
  /** `deserializeTxForLeios` (`LeiosDemoTypes.hs:1239-1246`, ouroboros-consensus 2416493b): a
    * transaction as an endorser block holds it, its block-body form with its validity flag
    * (`decodeDijkstraTopTxInBlock`, `Dijkstra/Tx.hs:175-182`, cardano-ledger 9df9f98c), the bytes
    * one item whole (`decodeFullAnnotator`), read with the bounds the block decoder reads a block
    * with (`LeiosBlock.decode`).
    */
  def deserializeTxForLeios(raw: Bytes): Either[EraTxError, Tx[TxLevel.Top, Dijkstra]] =
    CborRead
      .decode(raw, Cbor.Limits.Unbounded)
      .leftMap(EraTxError.Decode(_))
      .flatMap(DijkstraTx.inBlock)

  /** `resolveLeiosClosure` (`Leios.hs:167-177`, ouroboros-consensus 2416493b), on what the store's
    * `lookupEbClosure` gave for `eb`: none is [[LeiosClosureDefect.Missing]]; otherwise each
    * transaction in the endorser block's order with its hash, the first that does not decode
    * stopping the rest ([[LeiosClosureDefect.TxUndecodable]]), as a closure is only useful whole.
    */
  def resolveLeiosClosure(
      eb: EbHash,
      stored: Option[Vector[(LeiosTxHash, Bytes)]]
  ): Either[LeiosClosureDefect, Vector[(LeiosTxHash, Tx[TxLevel.Top, Dijkstra])]] =
    stored
      .toRight(LeiosClosureDefect.Missing(eb))
      .flatMap(
        _.traverse((txh, bs) =>
          deserializeTxForLeios(bs)
            .bimap(LeiosClosureDefect.TxUndecodable(eb, txh, _), txh -> _)
        )
      )

  /** The endorser block `eb` as the store holds it, its references' bytes `references` and its
    * closure `stored` ([[resolveLeiosClosure]]), decoded as `decodeEndorserBlock` decodes the
    * serialised endorser block `ResolveEndorserBlock` gives (ouroboros-consensus e22007791
    * `Shelley/Leios.hs:86-98`; [[EbReferences.decode]]): references the store does not hold, or
    * that do not decode, are the node's defect, as the reference's exception is.
    */
  def resolveEndorserBlock(
      eb: EbHash,
      references: Option[Bytes],
      stored: Option[Vector[(LeiosTxHash, Bytes)]]
  ): Either[LeiosClosureDefect, EndorserBlock] =
    for
      bytes <- references.toRight(LeiosClosureDefect.ReferencesMissing(eb))
      refs <- EbReferences.decode(bytes).leftMap(LeiosClosureDefect.ReferencesUndecodable(eb, _))
      txs <- resolveLeiosClosure(eb, stored)
    yield EndorserBlock(refs, txs.map(_._2))

  /** `mkMempoolEnv nes slot` (`Shelley/API/Mempool.hs:363-377`, cardano-ledger 9df9f98c): the slot,
    * no epoch (LEDGER takes the slot's), the least index, the parameters in force and the chain's
    * account of the state, which the caller reads from it.
    */
  def mkMempoolEnv(
      slot: BigInt,
      pp: PParams[Dijkstra],
      account: ChainAccountState
  ): LedgerEnv[Dijkstra] =
    LedgerEnv[Dijkstra](slot, None, TxIx.minBound, pp, account)

  /** `fromWithOrigin (SlotNo 0) (getTipSlot lst)` (`Leios.hs:237`, ouroboros-consensus 2416493b):
    * the slot of the state's tip, zero at the origin.
    */
  def tipSlot(tip: Option[SlotNo]): BigInt = tip.fold(BigInt(0))(_.toBigInt)

  /** The bytes of the closure's transactions (`sum (fromIntegral . (^. sizeTxF) <$> innerTxs)`,
    * `Leios.hs:223-224`, ouroboros-consensus 2416493b), which the state's cumulative transaction
    * bytes gain with the closure (`shelleyCumulativeTxBytes`, `:225-230`): each transaction's
    * `sizeTxF` as a `Word64`, summed modulo 2^64 as `Word64` 's `sum` is.
    */
  def closureTxBytes(txs: Vector[Tx[TxLevel.Top, Dijkstra]]): Word64 =
    txs.foldLeft(Word64.fromUnsigned(0L))((total, tx) =>
      Word64.wrappingAdd(
        total,
        Word64.fromUnsigned(EraTx.dijkstra.sizeTxF[TxLevel.Top](tx)(using BothLevels.Top))
      )
    )

  /** The events a rule run with `EPDiscard` tells (`ruleApplyTxValidation`, `asoEvents =
    * EPDiscard`, `Shelley/API/Mempool.hs:245-262`, cardano-ledger 9df9f98c): none kept.
    */
  private def discarded[F[_], Ev](using F: Applicative[F]): Tell[F, Chain[Ev]] =
    new Tell[F, Chain[Ev]]:
      val functor: Functor[F] = F
      def tell(events: Chain[Ev]): F[Unit] = F.unit

  /** `applyLeiosClosure` (`Leios.hs:210-252`, ouroboros-consensus 2416493b): the closure's
    * transactions, in order, each by Dijkstra's LEDGER (`ruleApplyTxValidation @"LEDGER"
    * ValidateNone`, `:240-252`) on the ledger state and the proposals it is given, the state before
    * the certifying block, unticked:
    *   - every transaction with the one environment `env` ([[mkMempoolEnv]] at the slot of that
    *     state's tip, [[tipSlot]]), its index the least;
    *   - each annotated by `mkStAnnTx` (Dijkstra's [[DijkstraStAnnTx.mkDijkstraStAnnTopTx]]) with
    *     an empty cache against the UTxO set as the transactions before it left it, the stored
    *     outputs of its every level's inputs, reference inputs and collateral read into the era;
    *   - with `ValidateNone` ([[applyUnchecked]]): no predicate checked ([[Judge.validateNone]]),
    *     so no failure is recorded and none is reported, and a predicate's condition is never
    *     evaluated, the annotation's members it reads never made; the static checks and the
    *     scripts' evaluation, the only labelled parts of the rules (`lblStatic`), skipped, as under
    *     [[TxEnv.Validation.NonStatic]], which `context` is given: UTXOS evaluates no script and
    *     takes the transaction's validity flag as it is; the events discarded.
    *
    * The reference's checks are lazy and a skipped one is never evaluated, as the Dijkstra rules'
    * predicates are here; the node still computes some values before the judgment drops what reads
    * them, the outputs of every input read from the store into the era among them (once, for the
    * annotation and LEDGER both), so a defect raised while computing one is raised here where the
    * reference meets none. A closure the committee certified passes them, and the difference is a
    * Gap (#54). The defects are the rules' ([[UtxoStateDefect]], [[LedgerDefect]], [[PoolDefect]],
    * [[GovDefect]], [[ScriptVerdictUnavailable]]).
    */
  def applyLeiosClosure[F[_]: Monad](
      env: LedgerEnv[Dijkstra],
      txs: Vector[Tx[TxLevel.Top, Dijkstra]],
      context: DijkstraUtxoContext,
      verdicts: Verdicts,
      decoder: ScriptDecoder[Id],
      slotToPOSIXTime: BigInt => Either[TranslationError, BigInt]
  )(using
      ask: Ask[F, Globals],
      state: Stateful[F, LedgerState[Dijkstra]],
      proposals: Stateful[F, Proposals[Dijkstra]],
      evaluator: ScriptEvaluator[F],
      unavailable: Raise[F, ScriptVerdictUnavailable],
      stateDefect: Raise[F, UtxoStateDefect],
      defect: Raise[F, LedgerDefect],
      poolDefect: Raise[F, PoolDefect],
      govDefect: Raise[F, GovDefect]
  ): F[Unit] =
    // the script-decoding cache only saves work, and no script is evaluated: empty
    // (`Leios.hs:249-251`, ouroboros-consensus 2416493b)
    txs.traverse_(tx =>
      applyUnchecked[F](
        env,
        tx,
        DijkstraLedgers.mkStAnnTx(slotToPOSIXTime, env.ledgerPp)(_, Map.empty, _),
        context,
        verdicts,
        decoder
      )
    )

  /** One transaction of a closure by Dijkstra's LEDGER with `ValidateNone` (`ruleApplyTxValidation @"LEDGER"
    * ValidateNone`, `Leios.hs:240-252`, ouroboros-consensus 2416493b), as [[applyLeiosClosure]]
    * applies each: the stored outputs of its every level's inputs, reference inputs and collateral
    * read from the state it is applied to into the era once, the transaction annotated against that
    * UTxO set (`annotate`, `mkStAnnTx`) and LEDGER judging it on the same set, as the reference
    * annotates and judges against `ms ^. utxoG`; no predicate checked ([[Judge.validateNone]]), so
    * none of the annotation's members is read but its sub-transactions, the labelled parts skipped
    * ([[TxEnv.Validation.NonStatic]]), the events discarded.
    */
  def applyUnchecked[F[_]: Monad](
      env: LedgerEnv[Dijkstra],
      tx: Tx[TxLevel.Top, Dijkstra],
      annotate: (UTxO[Dijkstra], Tx[TxLevel.Top, Dijkstra]) => StAnnTx[TxLevel.Top, Dijkstra],
      context: DijkstraUtxoContext,
      verdicts: Verdicts,
      decoder: ScriptDecoder[Id]
  )(using
      ask: Ask[F, Globals],
      state: Stateful[F, LedgerState[Dijkstra]],
      proposals: Stateful[F, Proposals[Dijkstra]],
      evaluator: ScriptEvaluator[F],
      unavailable: Raise[F, ScriptVerdictUnavailable],
      stateDefect: Raise[F, UtxoStateDefect],
      defect: Raise[F, LedgerDefect],
      poolDefect: Raise[F, PoolDefect],
      govDefect: Raise[F, GovDefect]
  ): F[Unit] =
    given Judge[F, LedgerPredFailure[Dijkstra]] = Judge.validateNone
    given Tell[F, Chain[LedgerEvent[Dijkstra]]] = discarded
    // no script is evaluated (`ValidateNone`), so there is none to tell the run of
    given Phase2Deferral[F, Dijkstra] = Phase2Deferral.now
    for
      current <- state.get
      utxo <- ShelleyUtxo.readStored[F, Dijkstra](
        ShelleyUtxo.restrictKeys(
          current.utxo.utxo.utxo,
          EraTx.dijkstra.bodyOf.allInputs(
            EraTx.dijkstra.body[TxLevel.Top](tx)(using BothLevels.Top)
          )
        )
      )
      _ <- DijkstraLedger.dijkstraLedgerTransitionOn[F](utxo)(
        env,
        annotate(utxo, tx),
        context.copy(validation = TxEnv.Validation.NonStatic),
        verdicts,
        decoder
      )
    yield ()
