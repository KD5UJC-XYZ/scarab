// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.rules

import cats.{Applicative, Functor, Id, Monad}
import cats.data.{Chain, NonEmptyChain}
import cats.mtl.{Ask, Raise, Stateful, Tell}
import cats.syntax.all.*
import xyz.kd5ujc.scarab.ledger.{LedgerDefect, TranslationError, TxEnv, Unsigned, Verdicts}
import xyz.kd5ujc.scarab.ledger.Unsigned.Width.W32
import xyz.kd5ujc.scarab.ledger.era.*
import xyz.kd5ujc.scarab.ledger.era.Relation.*
import xyz.kd5ujc.scarab.ledger.era.dijkstra.{DijkstraEraPParams, EbReferences, EndorserBlock}
import xyz.kd5ujc.scarab.ledger.rules.{Globals, Judge, Test}
import xyz.kd5ujc.scarab.ledger.state.{
  ChainAccountState,
  Dijkstra,
  EbAnnouncement,
  EpochNo,
  EraTag,
  LedgerState,
  SlotNo,
  TxIx
}
import xyz.kd5ujc.scarab.plutus.{ExUnits, ScriptDecoder, ScriptEvaluator}
import xyz.kd5ujc.scarab.protocol.EbHash

// The EB and EBLEDGERS rules of the Leios build (cardano-ledger 2db03976,
// `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/{Eb,EbLedgers}.hs`, c76a9ea0b, 34fd7e157,
// 9c2446a2c, ec3b6cb98, 42eadbdfe) and the application of an endorser block without validation that
// consensus makes of a certified one (`applyEndorserBlockNoValidation`,
// `Dijkstra/Block.hs:149-171`, 10320be00), which replaces rc-2026w47's application of the closure
// by consensus (`DijkstraClosure.applyLeiosClosure`).

/** `data EbLedgersPredFailure era` (`Dijkstra/Rules/EbLedgers.hs:108-113`, cardano-ledger
  * 2db03976), its constructors in the order of their tags (0 to 3, `:123-132`).
  */
enum EbLedgersPredFailure[E <: EraTag]:
  case EbLedgersLedgerFailure(failure: LedgerPredFailure[E])

  /** The bytes of the transactions so far (supplied) and `maxEndorserBlockTxsSize` (expected). */
  case EbLedgersEbTxsSizeTooBig(mismatch: Mismatch[RelLTEQ, Unsigned[W32]])

  /** The units of the transactions so far (supplied) and `maxEndorserBlockExUnits` (expected). */
  case EbLedgersEbExUnitsTooBig(mismatch: Mismatch[RelLTEQ, ExUnits])

  /** The reference scripts' bytes so far (supplied) and `maxRefScriptSizePerEndorserBlock`. */
  case EbLedgersEbRefScriptsSizeTooBig(mismatch: Mismatch[RelLTEQ, Long])

/** `data EbPredFailure era` (`Dijkstra/Rules/Eb.hs:114-122`, cardano-ledger 2db03976), its
  * constructors in the order of their tags (0 to 6, `:132-144`).
  */
enum EbPredFailure[E <: EraTag]:
  case EbLedgersFailure(failure: EbLedgersPredFailure[E])

  /** No announcement in the ledger state: the hash of the endorser block's references. */
  case EbWasNotAnnouncedInEB(hash: EbHash)

  /** The references' size (supplied) and `maxEndorserBlockReferencesSize` (expected). */
  case EbReferencesSizeTooBigInEB(mismatch: Mismatch[RelLTEQ, Long])

  /** The slot of the last tick (supplied) and the announcement's (expected). */
  case EbAnnouncementSlotMismatchInEB(mismatch: Mismatch[RelEQ, SlotNo])

  /** The references' hash (supplied) and the announced hash (expected). */
  case EbAnnouncementHashMismatchInEB(mismatch: Mismatch[RelEQ, EbHash])

  /** The references' size (supplied) and the announced size (expected). */
  case EbAnnouncementSizeMismatchInEB(mismatch: Mismatch[RelEQ, Long])

  /** The announced endorser block was applied before: the announced hash. */
  case EbAlreadyAppliedInEB(hash: EbHash)

object EbLedgersPredFailure:
  given [E <: EraTag]: CanEqual[EbLedgersPredFailure[E], EbLedgersPredFailure[E]] =
    CanEqual.derived

object EbPredFailure:
  given [E <: EraTag]: CanEqual[EbPredFailure[E], EbPredFailure[E]] = CanEqual.derived

/** `InvalidEndorserBlockReferences` (`Dijkstra/Block.hs:173-175`, cardano-ledger 2db03976): what
  * `applyEndorserBlockNoValidation` throws when the references of the endorser block it applies are
  * not the ones announced, or it was applied before. Consensus applies an endorser block only once
  * a block certifies the one announced and it is acquired, so the reference meets it as an
  * exception, the node's defect, never a refusal of a block.
  */
final case class InvalidEndorserBlockReferences(failures: NonEmptyChain[EbPredFailure[Dijkstra]])

/** The EB rule of Dijkstra (`Dijkstra/Rules/Eb.hs`, cardano-ledger 2db03976). */
object DijkstraEb:
  private val dp = DijkstraEraPParams.dijkstra

  /** `ppMaxEndorserBlockReferencesSizeL` (`Dijkstra/PParams.hs`, cardano-ledger 2db03976). */
  def maxEndorserBlockReferencesSize(pp: PParams[Dijkstra]): Unsigned[W32] =
    PParams.lensHKD[Dijkstra].andThen(dp.hkdMaxEndorserBlockReferencesSizeL[Identity]).get(pp)

  /** `validateEbReferencesSize` (`Eb.hs:246-259`, cardano-ledger 2db03976): the references' size at
    * most the parameter's.
    */
  def validateEbReferencesSize(
      pp: PParams[Dijkstra],
      refs: EbReferences
  ): Test[EbPredFailure[Dijkstra]] =
    val max = maxEndorserBlockReferencesSize(pp).value.toLong
    Test.failureUnless(
      refs.originalBytesSize <= max,
      EbPredFailure.EbReferencesSizeTooBigInEB(
        Mismatch[RelLTEQ, Long](refs.originalBytesSize, max)
      )
    )

  /** `validateEbAnnouncementSlot` (`Eb.hs:261-269`, cardano-ledger 2db03976): the slot of the last
    * tick the announcement's.
    */
  def validateEbAnnouncementSlot(
      ebA: EbAnnouncement,
      lastTickSlot: SlotNo
  ): Test[EbPredFailure[Dijkstra]] =
    Test.failureUnless(
      cats.Eq[SlotNo].eqv(lastTickSlot, ebA.slotNo),
      EbPredFailure.EbAnnouncementSlotMismatchInEB(
        Mismatch[RelEQ, SlotNo](lastTickSlot, ebA.slotNo)
      )
    )

  /** `validateEbAnnouncementHash` (`Eb.hs:271-282`, cardano-ledger 2db03976): the references' hash
    * the announced one.
    */
  def validateEbAnnouncementHash(
      announcement: xyz.kd5ujc.scarab.ledger.EbReferencesAnnouncement,
      refs: EbReferences
  ): Test[EbPredFailure[Dijkstra]] =
    Test.failureUnless(
      refs.hash.bytes == announcement.hash.bytes,
      EbPredFailure.EbAnnouncementHashMismatchInEB(
        Mismatch[RelEQ, EbHash](refs.hash, announcement.hash)
      )
    )

  /** `validateEbAnnouncementSize` (`Eb.hs:284-295`, cardano-ledger 2db03976): the references' size
    * the announced one.
    */
  def validateEbAnnouncementSize(
      announcement: xyz.kd5ujc.scarab.ledger.EbReferencesAnnouncement,
      refs: EbReferences
  ): Test[EbPredFailure[Dijkstra]] =
    Test.failureUnless(
      refs.originalBytesSize == announcement.size,
      EbPredFailure.EbAnnouncementSizeMismatchInEB(
        Mismatch[RelEQ, Long](refs.originalBytesSize, announcement.size)
      )
    )

  /** `validateEbNotApplied` (`Eb.hs:297-301`, cardano-ledger 2db03976): the announced endorser
    * block not applied yet.
    */
  def validateEbNotApplied(ebA: EbAnnouncement): Test[EbPredFailure[Dijkstra]] =
    Test.failureUnless(
      !ebA.isApplied,
      EbPredFailure.EbAlreadyAppliedInEB(ebA.announcement.hash)
    )

  /** `validateEbReferences` (`Eb.hs:231-244`, cardano-ledger 2db03976): the four checks of the
    * references against the announcement, in that order, every failure kept.
    */
  def validateEbReferences(
      pp: PParams[Dijkstra],
      ebA: EbAnnouncement,
      refs: EbReferences
  ): Test[EbPredFailure[Dijkstra]] =
    Test.all(
      validateEbReferencesSize(pp, refs),
      validateEbAnnouncementHash(ebA.announcement, refs),
      validateEbAnnouncementSize(ebA.announcement, refs),
      validateEbNotApplied(ebA)
    )

  /** The failures `applyEndorserBlockNoValidation` throws on (`Dijkstra/Block.hs:161-166`,
    * cardano-ledger 2db03976): none announced (`EbWasNotAnnouncedInEB`), or the references'
    * failures against the announcement ([[validateEbReferences]]); the slot is not checked.
    */
  def referencesValidation(
      pp: PParams[Dijkstra],
      announced: Option[EbAnnouncement],
      refs: EbReferences
  ): Option[NonEmptyChain[EbPredFailure[Dijkstra]]] =
    announced match
      case None      => Some(NonEmptyChain.one(EbPredFailure.EbWasNotAnnouncedInEB(refs.hash)))
      case Some(ebA) => Test.failures(validateEbReferences(pp, ebA, refs))

  /** The events a rule run with `EPDiscard` tells (`Dijkstra/Block.hs:167-168`, cardano-ledger
    * 2db03976): none kept.
    */
  private def discarded[F[_], Ev](using F: Applicative[F]): Tell[F, Chain[Ev]] =
    new Tell[F, Chain[Ev]]:
      val functor: Functor[F] = F
      def tell(events: Chain[Ev]): F[Unit] = F.unit

  /** `applyEndorserBlockNoValidation` (`Dijkstra/Block.hs:149-171`, cardano-ledger 2db03976): the
    * endorser block `eb` applied to the ledger state and the proposals the block that announced it
    * left, unticked, by the EB rule with no predicate checked (`ValidateNone`) and its events
    * discarded (`EPDiscard`), once its references hold against the state's announcement
    * ([[referencesValidation]], raised as [[InvalidEndorserBlockReferences]] otherwise):
    *   - the EB rule (`dijkstraEbTransition`, `Eb.hs:200-229`) at the slot of the state's last tick
    *     (`nesLastTickSlotNo`, set by TICK, `Shelley/Rules/Tick.hs:278`, cardano-ledger e8ec24278;
    *     `lastTickSlotNo` here, which the caller gives: the slot of the block that announced the
    *     endorser block, the state's tip) and its epoch, with the state's current parameters `pp`
    *     and chain account `account`: its predicates unchecked, EBLEDGERS on the ledger state;
    *   - EBLEDGERS (`ebLedgersTransition`, `EbLedgers.hs:188-211`): each transaction in order by
    *     Dijkstra's LEDGER with the slot, the epoch and its index (`LedgerEnv slot (Just epochNo)
    *     ix`), annotated against the UTxO set the transactions before it left, the stored outputs
    *     of its every level's inputs, reference inputs and collateral read into the era once, as
    *     LEDGER reads them; the limits of an endorser block (`validateEbTxsSize`,
    *     `validateEbExUnits`, `validateEbRefScriptsSize`, `:203-206`) are predicates, unchecked
    *     here;
    *   - then the announcement marked applied (`ebIsAppliedL .~ True`, `Eb.hs:226-229`).
    *
    * As under `ValidateNone` in the reference, no failure is recorded ([[Judge.validateNone]]), the
    * static checks and the scripts' evaluation, the labelled parts of the rules, are skipped
    * ([[TxEnv.Validation.NonStatic]]), so UTXOS evaluates no script and takes each transaction's
    * validity flag as it is, and no member of a transaction's annotation is read but its
    * sub-transactions. Each transaction is annotated with an empty script cache: the reference
    * passes on the one the annotation before it left (`cacheStAnnTxG`, `EbLedgers.hs:207`), which
    * only saves decoding work and which nothing reads here; reading it would evaluate members of
    * the annotation the reference leaves unevaluated. The defects are the rules'
    * ([[UtxoStateDefect]], [[LedgerDefect]], [[PoolDefect]], [[GovDefect]],
    * [[ScriptVerdictUnavailable]]).
    */
  def applyEndorserBlockNoValidation[F[_]: Monad](
      lastTickSlotNo: SlotNo,
      pp: PParams[Dijkstra],
      account: ChainAccountState,
      eb: EndorserBlock,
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
      govDefect: Raise[F, GovDefect],
      invalid: Raise[F, InvalidEndorserBlockReferences]
  ): F[Unit] =
    given Judge[F, LedgerPredFailure[Dijkstra]] = Judge.validateNone
    given Tell[F, Chain[LedgerEvent[Dijkstra]]] = discarded
    // no script is evaluated (`ValidateNone`), so there is none to tell the run of
    given Phase2Deferral[F, Dijkstra] = Phase2Deferral.now
    val t = EraTx.dijkstra
    for
      before <- state.get
      _ <- referencesValidation(pp, before.lastEbAnnouncement, eb.references).fold(Monad[F].unit)(
        failures =>
          invalid.raise[InvalidEndorserBlockReferences, Unit](
            InvalidEndorserBlockReferences(failures)
          )
      )
      globals <- ask.ask[Globals]
      epochNo = EpochNo.fromUnsigned(globals.epochOf(lastTickSlotNo.toBigInt).toLong)
      _ <- TxIx.enumerate(eb.transactions).traverse_ { (tx, ix) =>
        for
          current <- state.get
          utxo <- ShelleyUtxo.readStored[F, Dijkstra](
            ShelleyUtxo.restrictKeys(
              current.utxo.utxo.utxo,
              t.bodyOf.allInputs(t.body[TxLevel.Top](tx)(using BothLevels.Top))
            )
          )
          _ <- DijkstraLedger.dijkstraLedgerTransitionOn[F](utxo)(
            LedgerEnv[Dijkstra](lastTickSlotNo.toBigInt, Some(epochNo), ix, pp, account),
            DijkstraLedgers.mkStAnnTx(slotToPOSIXTime, pp)(utxo, Map.empty, tx),
            context.copy(validation = TxEnv.Validation.NonStatic),
            verdicts,
            decoder
          )
        yield ()
      }
      _ <- state.modify(ls =>
        ls.copy(lastEbAnnouncement =
          ls.lastEbAnnouncement.map(EbAnnouncement.isApplied.replace(true))
        )
      )
    yield ()
