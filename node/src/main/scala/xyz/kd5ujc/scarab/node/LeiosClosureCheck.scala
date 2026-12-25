// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.data.{NonEmptyChain, NonEmptyVector}
import cats.effect.{Async, Sync}
import cats.mtl.Raise
import cats.syntax.all.*
import cats.{Id, Monad}
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.leios.{
  EbClosureVerdict,
  OnTxValidated,
  TxState,
  ValidationInfo,
  VersionWord16,
  WhetherContinue
}
import xyz.kd5ujc.scarab.ledger.{StorageError, TxEnv, Unsigned, WitnessCheck}
import xyz.kd5ujc.scarab.ledger.Unsigned.Width.W32
import xyz.kd5ujc.scarab.ledger.era.{
  BothLevels,
  EraTx,
  EraTxBody,
  EraTxError,
  Mismatch,
  PParams,
  PParamsHKD,
  Tx,
  TxLevel
}
import xyz.kd5ujc.scarab.ledger.era.Relation.{RelEQ, RelLTEQ}
import xyz.kd5ujc.scarab.ledger.era.dijkstra.{DijkstraEraPParams, DijkstraTx, EbReferences}
import xyz.kd5ujc.scarab.ledger.era.rules.{
  DijkstraClosure,
  DijkstraEb,
  DijkstraLedgerPredFailure,
  EbPredFailure,
  ShelleyUtxow
}
import xyz.kd5ujc.scarab.ledger.rules.Test
import xyz.kd5ujc.scarab.ledger.rules.{Globals, Sts, Tick, TickFailure}
import xyz.kd5ujc.scarab.ledger.state.{
  Dijkstra,
  EbAnnouncement,
  NewEpochState,
  ShelleyBasedEra,
  SlotNo,
  TxIx
}
import xyz.kd5ujc.scarab.node.mempool.{DijkstraPoolEnv, DijkstraState, Rejection}
import xyz.kd5ujc.scarab.plutus.ExUnits
import xyz.kd5ujc.scarab.protocol.{EbPoint, LeiosTxHash}
import xyz.kd5ujc.scarab.storage.{UtxoReadView, UtxoStore}

/** Why rc-2026w51's voter refuses an endorser block: the checks of the ledger's re-builder that
  * consensus validates it with (`validateEraEndorserBlock`, ouroboros-consensus ee9649b0
  * `ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Leios.hs:221-307`;
  * `EbReBuilderInitError`, `EbReBuilderError`, `EbReBuilderFinalizerError`,
  * `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Block/Endorser/ReBuilder.hs:129-176`,
  * cardano-ledger 8261c3ff), and a transaction's own refusal by LEDGER ([[TxInvalid]]). A
  * transaction the node gives no verdict on is its own [[Rejection.DijkstraUnjudged]].
  */
enum EbRefusal:
  /** The references against the state's announcement and `maxEndorserBlockReferencesSize`
    * (`EbReBuilderInitNoAnnouncement`, `EbReBuilderInitEbReferencesSizeTooBig`,
    * `EbReBuilderInitEbAnnouncementHashMismatch`, `...SizeMismatch`,
    * `EbReBuilderInitEbAlreadyApplied`, `EbReBuilderInitEbAnnouncementSlotMismatch`), the EB rule's
    * own failure.
    */
  case Announcement(failure: EbPredFailure[Dijkstra])

  /** The transaction at `index` does not apply: LEDGER's failures on it, in the order the judgment
    * reports them (`EbReBuilderTxError txIx (DijkstraEbReBuilderTxError failures)`,
    * `ReBuilder.hs:163, 215-216, 368-370`, cardano-ledger 8261c3ff, which consensus reports as
    * `EndorsedTxInvalid ix err`, ouroboros-consensus ee9649b0 `Shelley/Leios.hs:289, 315-317`). The
    * index is the transaction's position in the endorser block (`Map.size ebrbsTxs`,
    * `ReBuilder.hs:342`), which LEDGER's environment does not carry (`ledgerIx = minBound`,
    * `:393`).
    */
  case TxInvalid(index: Int, failures: NonEmptyChain[DijkstraLedgerPredFailure[Dijkstra]])

  /** The transaction at `index` is not the one its reference names. */
  case TxHashMismatch(index: Int, mismatch: Mismatch[RelEQ, LeiosTxHash])

  /** The transaction at `index` is not the size its reference declares. */
  case TxSizeMismatch(index: Int, mismatch: Mismatch[RelEQ, Long])

  /** More transactions than references: no reference at `index`. */
  case NoSuchReference(index: Int)

  /** The transactions' bytes so far (supplied) past `maxEndorserBlockTxsSize` (expected). */
  case TxsSizeTooBig(mismatch: Mismatch[RelLTEQ, Long])

  /** The transactions' units so far (supplied) past `maxEndorserBlockExUnits` (expected). */
  case ExUnitsTooBig(mismatch: Mismatch[RelLTEQ, ExUnits])

  /** The batches' reference scripts so far (supplied) past `maxRefScriptSizePerEndorserBlock`. */
  case RefScriptsSizeTooBig(mismatch: Mismatch[RelLTEQ, Long])

  /** Fewer transactions than references: the hashes of those missing. */
  case MissingTxs(hashes: NonEmptyVector[LeiosTxHash])

  /** The endorser block's references do not decode (`InvalidEndorserBlock` of the `DecoderError` of
    * `decodeEndorserBlock`, ouroboros-consensus ee9649b0
    * `ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Leios.hs:137-149,
    * 243-244`).
    */
  case UndecodableReferences(cause: xyz.kd5ujc.scarab.ledger.LedgerDecodeError)

  /** The stored transaction `tx` does not decode as an endorser block's transaction (the same
    * `InvalidEndorserBlock`, of the transaction's `DecoderError`).
    */
  case UndecodableTx(tx: LeiosTxHash, cause: EraTxError)

  def message: String = this match
    case Announcement(f) => s"not the announced endorser block: $f"
    case TxHashMismatch(i, m) =>
      s"transaction $i is ${m.supplied.bytes.hex}, its reference ${m.expected.bytes.hex}"
    case TxSizeMismatch(i, m) =>
      s"transaction $i of ${m.supplied} bytes, its reference ${m.expected}"
    case TxInvalid(i, fs) =>
      s"transaction $i does not apply: ${fs.toChain.toVector.mkString("; ")}"
    case NoSuchReference(i) => s"no reference for transaction $i"
    case TxsSizeTooBig(m)   => s"transactions of ${m.supplied} bytes, at most ${m.expected}"
    case ExUnitsTooBig(m) =>
      s"transactions of ${m.supplied.mem}/${m.supplied.steps} units, at most " +
        s"${m.expected.mem}/${m.expected.steps}"
    case RefScriptsSizeTooBig(m) =>
      s"reference scripts of ${m.supplied} bytes, at most ${m.expected}"
    case MissingTxs(hs)               => s"${hs.length} transactions missing"
    case UndecodableReferences(cause) => s"the endorser block does not decode: $cause"
    case UndecodableTx(tx, cause)     => s"transaction ${tx.bytes.hex} does not decode: $cause"

/** The check a voter runs on an endorser block's closure before it votes (`validateEndorserBlock`,
  * ouroboros-consensus ee9649b0 `Ouroboros/Consensus/Block/SupportsLeios.hs:68-82`, of a
  * Shelley-based era `ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/
  * Leios.hs:221-307`): the endorser block re-built by the ledger's re-builder on the announcing
  * block's ledger state, at the endorser block's slot, which is its announcer's: the state its
  * transactions meet if a later block certifies it. A transaction the node's [[LeiosTxCache]] holds
  * as validated under the major protocol version of that state is reapplied, only its
  * state-dependent checks run again; every other one is applied in full, and those that pass the
  * re-builder are recorded in the cache as validated under that version, also when a later one
  * sinks the closure or the check is stopped (`recordTxCache`, `Leios/Voting.hs:455-457, 489-497`).
  */
object LeiosClosureCheck:

  /** How a closure's transaction is taken (the cached flag of `validateEraEndorserBlock` and
    * `supply`, ouroboros-consensus ee9649b0 `Shelley/Leios.hs:256-260, 296-304`).
    */
  enum Step derives CanEqual:
    /** The cache holds it as validated under the state's major version: supplied as validated,
      * LEDGER without the static checks.
      */
    case Reapply

    /** Anything else: supplied as it is, LEDGER with every check. */
    case Apply

    /** The validation LEDGER runs the transaction with (`ReBuilder.hs:310-326`, cardano-ledger
      * 8261c3ff).
      */
    def validation: TxEnv.Validation = this match
      case Reapply => TxEnv.Validation.NonStatic
      case Apply   => TxEnv.Validation.All

    /** What `OnTxValidated` is told of `tx` taken so, once it validated (`next`,
      * ouroboros-consensus ee9649b0 `Shelley/Leios.hs:280-294`).
      */
    def info(tx: LeiosTxHash): ValidationInfo = this match
      case Reapply => ValidationInfo.Reapplied(tx)
      case Apply   => ValidationInfo.Applied(tx)

  object Step:
    /** The step of a transaction the cache holds as `cached`, under `protVer` (`lookupTxCache`, `==
      * SJust (TxValidated protocolVersion)`, `Leios/Voting.hs:513-515` at ouroboros-consensus
      * ee9649b0).
      */
    def of(cached: Option[LeiosTxCache.State], protVer: VersionWord16): Step =
      if cached == Some(TxState.Validated(protVer)) then Reapply else Apply

  /** What [[goValidate]] reached: the verdict, and the transactions it validated in full that
    * applied, each with its offset in the body, which the cache records (`summaryApplied`,
    * ouroboros-consensus ee9649b0 `Ouroboros/Consensus/Block/SupportsLeios.hs:138-139`).
    */
  final case class Checked(
      verdict: EbClosureVerdict[Rejection | EbRefusal, Nothing],
      validated: Vector[(Int, LeiosTxHash)]
  )

  /** What a closure check ended with (`ValidationResult`, ouroboros-consensus ee9649b0
    * `Ouroboros/Consensus/Block/SupportsLeios.hs`): the verdict, and what records the transactions
    * it validated in full in the cache, which its caller runs however the check ended
    * (`recordTxCache`, `Ouroboros/Consensus/Leios/Voting.hs:455-457`), once it read the clock.
    */
  final case class Ended[F[_], +I](verdict: EbClosureVerdict[I, Nothing], record: F[Unit])

  /** What the re-builder holds a closure to (`EbReBuilderState`, `ReBuilder.hs:102-118`,
    * cardano-ledger 8261c3ff): the references, each transaction's hash and declared size in order,
    * and the endorser block's limits of the state's parameters.
    */
  final case class Rebuild(
      references: Vector[(LeiosTxHash, Unsigned[W32])],
      limits: EbLimits
  )

  /** The endorser block's limits (`ppMaxEndorserBlockReferencesSizeL`,
    * `ppMaxEndorserBlockTxsSizeL`, `ppMaxEndorserBlockExUnitsL`,
    * `ppMaxRefScriptSizePerEndorserBlockL`, `Dijkstra/PParams.hs`, cardano-ledger 8261c3ff).
    */
  final case class EbLimits(references: Long, txs: Long, units: ExUnits, refScripts: Long)

  object EbLimits:
    private val dp = DijkstraEraPParams.dijkstra
    private def param[A](lens: monocle.Lens[PParamsHKD[Id, Dijkstra], A])(pp: PParams[Dijkstra]) =
      PParams.lensHKD[Dijkstra].andThen(lens).get(pp)

    def of(pp: PParams[Dijkstra]): EbLimits =
      EbLimits(
        param(dp.hkdMaxEndorserBlockReferencesSizeL[Id])(pp).value.toLong,
        param(dp.hkdMaxEndorserBlockTxsSizeL[Id])(pp).value.toLong,
        param(dp.hkdMaxEndorserBlockExUnitsL[Id])(pp).unOrdExUnits.units,
        param(dp.hkdMaxRefScriptSizePerEndorserBlockL[Id])(pp).value.toLong
      )

  /** `mkInitEbReBuilderStateDijkstra` 's checks (`ReBuilder.hs:231-270`, cardano-ledger 8261c3ff),
    * the first failure the refusal: an announcement in the state (`EbReBuilderInitNoAnnouncement`),
    * the references' size at most `maxEndorserBlockReferencesSize`, their hash and size the
    * announced ones, the announced endorser block not applied, and the announcement's slot the
    * state's last tick (`lastTickSlot`). The sizes the references declare are not summed here: each
    * is checked against its transaction, and the transactions' own bytes against
    * `maxEndorserBlockTxsSize` as they apply ([[checkLimits]]).
    */
  def initChecks(
      announced: Option[EbAnnouncement],
      lastTickSlot: SlotNo,
      references: EbReferences,
      pp: PParams[Dijkstra]
  ): Either[EbRefusal, Unit] =
    def first(check: Test[EbPredFailure[Dijkstra]]): Either[EbRefusal, Unit] =
      Test.failures(check).fold(Right(()))(fs => Left(EbRefusal.Announcement(fs.head)))
    for
      ebA <- announced.toRight(
        EbRefusal.Announcement(EbPredFailure.EbWasNotAnnouncedInEB(references.hash))
      )
      _ <- first(DijkstraEb.validateEbReferencesSize(pp, references))
      _ <- first(DijkstraEb.validateEbAnnouncementHash(ebA.announcement, references))
      _ <- first(DijkstraEb.validateEbAnnouncementSize(ebA.announcement, references))
      _ <- first(DijkstraEb.validateEbNotApplied(ebA))
      _ <- first(DijkstraEb.validateEbAnnouncementSlot(ebA, lastTickSlot))
    yield ()

  /** The state `nes` ticked to `slot` by Dijkstra's TICK: the base [[LeiosPrevalidation]] checks a
    * closure's transactions on before the block that announces it is selected. The voter ticks
    * nothing: it checks a closure on the announcing block's own state, the endorser block's slot
    * being its announcer's (`validateEraEndorserBlock`, ouroboros-consensus ee9649b0
    * `ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Leios.hs:251-265`).
    */
  def ticked(
      rules: Globals,
      nes: NewEpochState[Dijkstra],
      slot: SlotNo
  ): Either[TickFailure, DijkstraState] =
    Sts(Tick.sts[Dijkstra](using ShelleyBasedEra.SDijkstra))(rules, (), nes, slot)
      .map(DijkstraState.of)

  /** `protocolVersion = toVersionWord16 . pvMajor` of the state's parameters
    * (`Shelley/Leios.hs:267-269` at ouroboros-consensus ee9649b0).
    */
  def protVerOf(state: DijkstraState): VersionWord16 =
    VersionWord16.toVersionWord16(state.protocolMajor)

  /** `go` over `snocTxEbReBuilder` (ouroboros-consensus ee9649b0 `Shelley/Leios.hs:273-294`), never
    * told to stop: each transaction of the closure, in its order, on the state the ones before it
    * left, at the slot and in the context of `env`, by Dijkstra's LEDGER as the re-builder applies
    * it (`snocTxEbReBuilderDijkstra`, `ReBuilder.hs:290-397`, cardano-ledger 8261c3ff;
    * [[DijkstraState.rebuild]]) with its step's validation ([[Step.validation]]). The first that
    * does not apply ends the check, LEDGER's failures and its position the verdict
    * ([[EbRefusal.TxInvalid]]); one the node gives no verdict on ([[Rejection.DijkstraUnjudged]])
    * ends it as well, and no vote is cast for the block. A valid closure counts the transactions
    * reapplied and those applied (`ValidationSummary`).
    *
    * With a [[Rebuild]], each transaction's reference and the endorser block's limits are checked
    * with it ([[applied]]), and after the last, a reference with no transaction
    * (`finalizeEbReBuilder`, `EbReBuilderMissingTxsError`). A transaction refused there is not
    * recorded as validated, as one refused by the rules is not.
    */
  def goValidate(
      closure: Vector[(LeiosTxHash, Tx[TxLevel.Top, Dijkstra], Step)],
      state: DijkstraState,
      env: DijkstraPoolEnv,
      rebuild: Option[Rebuild] = None
  ): Checked =
    finished(
      closure,
      rebuild,
      closure.zipWithIndex.foldLeft[Either[Stop, At]](Right(At.start(state))) {
        case (Right(at), (entry, index)) => applied(env, rebuild, at, entry, index)
        case (stopped @ Left(_), _)      => stopped
      }
    )

  /** [[goValidate]] that tells `onTxValidated` of each transaction once it validated and goes on
    * only if told so, as `go` does ([[walk]]): once it answers [[WhetherContinue.StopValidating]]
    * the check ends with [[EbClosureVerdict.Stopped]], after the last transaction too, and the
    * transactions validated in full so far, that one among them, which the cache records as on any
    * other end (`next`, ouroboros-consensus ee9649b0
    * `ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Leios.hs:290-294`).
    */
  def goValidateWhile[F[_]: Sync](
      closure: Vector[(LeiosTxHash, Tx[TxLevel.Top, Dijkstra], Step)],
      state: DijkstraState,
      env: DijkstraPoolEnv,
      rebuild: Option[Rebuild],
      onTxValidated: OnTxValidated[F]
  ): F[Checked] =
    walk(closure, At.start(state))((_, entry) => onTxValidated(entry._3.info(entry._1)))(
      (at, entry, index) =>
        // each transaction on the blocking pool, as the whole check is where nothing asks
        Sync[F].blocking(applied(env, rebuild, at, entry, index))
    ).map {
      case Walked.Through(at)   => finished(closure, rebuild, Right(at))
      case Walked.Refused(stop) => finished(closure, rebuild, Left(stop))
      case Walked.Stopped(at)   => Checked(EbClosureVerdict.Stopped, at.validated)
    }

  /** How a [[walk]] ended: past its last item at `at`, at an item `step` refused, or told to stop
    * after the item that reached `at`.
    */
  enum Walked[+E, +A]:
    case Through(at: A)
    case Refused(refusal: E)
    case Stopped(at: A)

  /** `go` 's walk over a closure (ouroboros-consensus ee9649b0 `ouroboros-consensus-cardano/src/
    * shelley/Ouroboros/Consensus/Shelley/Leios.hs:273-294`): each item taken by `step` on what the
    * ones before it reached, until the first refusal, of which `taken` is not told; after each item
    * taken, the last too, `taken` is told of it with what it reached, and the walk stops where it
    * answers [[WhetherContinue.StopValidating]].
    */
  def walk[F[_]: Monad, X, E, A](items: Vector[X], start: A)(
      taken: (A, X) => F[WhetherContinue]
  )(step: (A, X, Int) => F[Either[E, A]]): F[Walked[E, A]] =
    Monad[F].tailRecM((start, 0)) { (at, index) =>
      items.lift(index) match
        case None => Monad[F].pure(Right(Walked.Through(at)))
        case Some(item) =>
          step(at, item, index).flatMap {
            case Left(refusal) => Monad[F].pure(Right(Walked.Refused(refusal)))
            case Right(next) =>
              taken(next, item).map {
                case WhetherContinue.StopValidating     => Right(Walked.Stopped(next))
                case WhetherContinue.ContinueValidating => Left((next, index + 1))
              }
          }
    }

  /** How far [[goValidate]] got: the state the transactions so far left, how many it reapplied,
    * those it validated in full, and the re-builder's totals of them (`ConwayBlockBodyLimits`,
    * `Conway/BlockBody.hs:39-50`, cardano-ledger 8261c3ff: `Word32` wrapping transaction bytes).
    */
  private final case class At(
      state: DijkstraState,
      reapplied: Int,
      validated: Vector[(Int, LeiosTxHash)],
      txsSize: Unsigned[W32],
      units: ExUnits,
      refScripts: Long
  )

  private object At:
    def start(state: DijkstraState): At =
      At(state, 0, Vector.empty, Unsigned.wrapping[W32](BigInt(0)), ExUnits.zero, 0L)

  /** A refusal, and the transactions validated in full before it. */
  private type Stop = (Rejection | EbRefusal, Vector[(Int, LeiosTxHash)])

  /** One transaction of [[goValidate]], the `index` th, on what the ones before it reached
    * (`snocTxEbReBuilderDijkstra`, `ReBuilder.hs:308-330`, cardano-ledger 8261c3ff): a cached
    * transaction (`Step.Reapply`) has its reference checked before LEDGER reapplication, whereas an
    * uncached transaction (`Step.Apply`) runs LEDGER first and checks its reference after; both
    * check the cumulative block limits after LEDGER.
    */
  private def applied(
      env: DijkstraPoolEnv,
      rebuild: Option[Rebuild],
      at: At,
      entry: (LeiosTxHash, Tx[TxLevel.Top, Dijkstra], Step),
      index: Int
  ): Either[Stop, At] =
    val (txh, tx, step) = entry
    for
      _ <- (step, rebuild) match
        case (Step.Reapply, Some(r)) =>
          checkReference(r, index, tx).leftMap[Stop](_ -> at.validated)
        case _ => Right(())
      // with a re-builder, the batch's reference scripts against the set before it
      // (`dsattRefScriptsSize`), from the same reading of the outputs as LEDGER's
      ran <- rebuild
        .fold(at.state.rebuild(tx, env, step.validation).map(None -> _))(_ =>
          at.state.rebuildSized(tx, env, step.validation).map((size, r) => Some(size) -> r)
        )
        .leftMap[Stop](_ -> at.validated)
      (refScripts, result) = ran
      next <- result.leftMap[Stop](fs => EbRefusal.TxInvalid(index, fs) -> at.validated)
      _ <- (step, rebuild) match
        case (Step.Apply, Some(r)) =>
          checkReference(r, index, tx).leftMap[Stop](_ -> at.validated)
        case _ => Right(())
      counted <- rebuild.fold(Right(at)) { r =>
        checkLimits(
          r,
          tx,
          at.txsSize,
          at.units,
          at.refScripts + refScripts.getOrElse(0L)
        )
          .bimap(
            _ -> at.validated,
            (txsSize, units, refs) => at.copy(txsSize = txsSize, units = units, refScripts = refs)
          )
      }
    yield step match
      case Step.Reapply => counted.copy(state = next, reapplied = at.reapplied + 1)
      case Step.Apply   => counted.copy(state = next, validated = at.validated :+ (index -> txh))

  /** The verdict of [[goValidate]] once every transaction applied, or one did not: after the last,
    * a reference with no transaction is [[EbRefusal.MissingTxs]] (`finalizeEbReBuilder`).
    */
  private def finished(
      closure: Vector[(LeiosTxHash, Tx[TxLevel.Top, Dijkstra], Step)],
      rebuild: Option[Rebuild],
      reached: Either[Stop, At]
  ): Checked =
    reached
      .flatMap(at =>
        rebuild
          .flatMap(r => NonEmptyVector.fromVector(r.references.drop(closure.size).map(_._1)))
          .map(missing => (EbRefusal.MissingTxs(missing), at.validated))
          .toLeft(at)
      )
      .fold(
        (refusal, validated) => Checked(EbClosureVerdict.Invalid(refusal), validated),
        at => Checked(EbClosureVerdict.Valid(at.reapplied, at.validated.size), at.validated)
      )

  /** `lookupEbReference` and `validateClaimedSizeAndHash` (`ReBuilder.hs:343-351, 381-387`,
    * cardano-ledger 8261c3ff): the reference at `index` names `tx` 's hash
    * ([[DijkstraEb.validateEbTxHash]]) and declares its original size
    * ([[DijkstraEb.validateEbTxSize]]).
    */
  private[node] def checkReference(
      r: Rebuild,
      index: Int,
      tx: Tx[TxLevel.Top, Dijkstra]
  ): Either[EbRefusal, Unit] =
    for
      txIx <- TxIx.txIxFromIntegral(index).toRight(EbRefusal.NoSuchReference(index))
      reference <- r.references.lift(index).toRight(EbRefusal.NoSuchReference(index))
      (claimedHash, claimedSize) = reference
      _ <- Test
        .failures(DijkstraEb.validateEbTxHash(txIx, claimedHash, tx))
        .fold(Right(()))(fs => Left(EbRefusal.TxHashMismatch(fs.head.ix.index, fs.head.mismatch)))
      _ <- Test
        .failures(DijkstraEb.validateEbTxSize(txIx, claimedSize, tx))
        .fold(Right(()))(fs =>
          Left(
            EbRefusal.TxSizeMismatch(
              fs.head.ix.index,
              Mismatch(
                fs.head.mismatch.supplied.value.toLong,
                fs.head.mismatch.expected.value.toLong
              )
            )
          )
        )
    yield ()

  /** `validateBlockLimits` (`ReBuilder.hs:372-380`, `Conway/BlockBody.hs:39-50`,
    * `Dijkstra/Rules/EbLedgers.hs:281-312`, cardano-ledger 8261c3ff): wrapping `Word32` transaction
    * bytes, cumulative execution units, and cumulative reference scripts' bytes.
    */
  private[node] def checkLimits(
      r: Rebuild,
      tx: Tx[TxLevel.Top, Dijkstra],
      txsSize: Unsigned[W32],
      units: ExUnits,
      refScripts: Long
  ): Either[EbRefusal, (Unsigned[W32], ExUnits, Long)] =
    val totalSize = Unsigned.wrapping[W32](
      txsSize.value + DijkstraTx.originalBytesSize32(tx).value
    )
    val totalUnits = units + EraTx.dijkstra.getTotalExUnits[TxLevel.Top](tx)(using BothLevels.Top)
    for
      _ <- Either.cond(
        totalSize.value.toLong <= r.limits.txs,
        (),
        EbRefusal.TxsSizeTooBig(Mismatch(totalSize.value.toLong, r.limits.txs))
      )
      _ <- Either.cond(
        totalUnits.fits(r.limits.units),
        (),
        EbRefusal.ExUnitsTooBig(Mismatch(totalUnits, r.limits.units))
      )
      _ <- Either.cond(
        refScripts <= r.limits.refScripts,
        (),
        EbRefusal.RefScriptsSizeTooBig(Mismatch(refScripts, r.limits.refScripts))
      )
    yield (totalSize, totalUnits, refScripts)

  /** `snocTxEbReBuilderDijkstra` 's reference and block-limit checks (`ReBuilder.hs:310-330`,
    * cardano-ledger 8261c3ff): [[checkReference]] followed by [[checkLimits]].
    */
  private[node] def snoc(
      r: Rebuild,
      index: Int,
      tx: Tx[TxLevel.Top, Dijkstra],
      txsSize: Unsigned[W32],
      units: ExUnits,
      refScripts: Long
  ): Either[EbRefusal, (Unsigned[W32], ExUnits, Long)] =
    checkReference(r, index, tx) *> checkLimits(r, tx, txsSize, units, refScripts)

  /** `goValidate` with every transaction applied in full: the check of a node with an empty cache.
    */
  def applyClosure(
      closure: Vector[(LeiosTxHash, Tx[TxLevel.Top, Dijkstra])],
      state: DijkstraState,
      env: DijkstraPoolEnv
  ): EbClosureVerdict[Rejection | EbRefusal, Nothing] =
    goValidate(closure.map((h, t) => (h, t, Step.Apply)), state, env).verdict

  /** The witness signature checks applying `tx` in full asks for: its own (UTXOW,
    * [[ShelleyUtxow.verifiedWitsAsked]] at the top level), then each sub-transaction's in the order
    * read, each of its own body's hash (SUBUTXOW, at the sub-transaction level).
    */
  def witnessChecks(tx: Tx[TxLevel.Top, Dijkstra]): Vector[WitnessCheck] =
    val t = EraTx.dijkstra
    ShelleyUtxow.verifiedWitsAsked[Dijkstra, TxLevel.Top](tx)(using t, BothLevels.Top) ++
      EraTxBody.dijkstra
        .subTransactions(t.body[TxLevel.Top](tx)(using BothLevels.Top))
        .toVector
        .flatMap(sub =>
          ShelleyUtxow.verifiedWitsAsked[Dijkstra, TxLevel.Sub](sub)(using t, BothLevels.Sub)
        )

  /** `validateEraEndorserBlock` (ouroboros-consensus ee9649b0
    * `ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Leios.hs:221-307`) of the
    * endorser block at `point` as the store holds it: the bytes of its references, `endorsement`,
    * and of the transactions they name, in order, each with the hash of the reference it is stored
    * under, `transactions`. It is checked on `state`, the announcing block's own, which no tick
    * moves since the endorser block's slot is its announcer's (`:264-265`): the references, then
    * each transaction, decoded (`decodeEndorserBlock`, `:137-149`), the first that does not decode
    * an [[EbRefusal]] (`InvalidEndorserBlock`, `:244`); the re-builder's first checks
    * ([[initChecks]], `mkInitEbReBuilderState`, `:253-254`); then the stored outputs every
    * transaction's inputs name read from `utxoStore` (`readTables` of `endorserBlockKeys`, `:251`,
    * which reads them before those checks, to the same verdict); then each transaction's step
    * decided against one read of `cache` under the state's major version (`lookupTxCache`,
    * `:256-260`), [[goValidate]] telling `onTxValidated` of each transaction that validated and
    * going on only if told so ([[goValidateWhile]]). The transactions it validated in full are for
    * the caller to record in `cache` in one update, whatever the verdict, also when it stopped
    * ([[Ended]]; `recordTxCache`, `Ouroboros/Consensus/Leios/Voting.hs:455-457, 489-497`).
    *
    * The body and closure are read before it, as the reference's voter reads them before it times
    * the check (`Ouroboros/Consensus/Leios/Voting.hs:437-443`), so the check reads only the stored
    * outputs and the cache, and no verdict of it is [[EbClosureVerdict.Unreadable]].
    *
    * While the outputs are read, `warm` is given the witness signature checks ([[witnessChecks]])
    * of the transactions an earlier read of `cache` would apply in full (a reapplied one checks no
    * witness), so that a node verifies them in parallel ahead of the sequential application and
    * `env` 's verdicts hand them over ([[VerificationCache.warmWitnesses]]). The verdicts are the
    * same: the order of the application, the first refusal and the transactions validated do not
    * depend on `warm`, only how long the check takes.
    */
  def checkEbClosure[F[_]: Async](
      endorsement: Bytes,
      transactions: Vector[(LeiosTxHash, Bytes)],
      utxoStore: Option[UtxoReadView[F]],
      cache: LeiosTxCache[F],
      warm: Vector[WitnessCheck] => F[Unit],
      point: EbPoint,
      state: DijkstraState,
      env: DijkstraPoolEnv,
      onTxValidated: OnTxValidated[F]
  )(using Raise[F, StorageError]): F[Ended[F, Rejection | EbRefusal]] =
    val limits = EbLimits.of(state.parameters)
    val decoded = for
      refs <- EbReferences
        .decode(endorsement, env.build)
        .leftMap(EbRefusal.UndecodableReferences(_))
      closure <- transactions.traverse((txh, bytes) =>
        DijkstraClosure
          .deserializeTxForLeios(bytes, env.build)
          .bimap(EbRefusal.UndecodableTx(txh, _), txh -> _)
      )
      // the state's last tick is the announcing block's slot, the endorser block's
      _ <- initChecks(
        state.ls.lastEbAnnouncement,
        SlotNo.fromUnsigned(point.slot.toBigInt.longValue),
        refs,
        state.parameters
      )
    yield (refs, closure)
    decoded.fold(
      refusal => Async[F].pure(Ended(EbClosureVerdict.Invalid(refusal), Async[F].unit)),
      (refs, closure) =>
        rebuilt(
          refs,
          closure,
          limits,
          utxoStore,
          cache,
          warm,
          point,
          state,
          env,
          onTxValidated
        )
    )

  /** [[checkEbClosure]], with what it validated recorded. */
  def validateEbClosure[F[_]: Async](
      endorsement: Bytes,
      transactions: Vector[(LeiosTxHash, Bytes)],
      utxoStore: Option[UtxoReadView[F]],
      cache: LeiosTxCache[F],
      warm: Vector[WitnessCheck] => F[Unit],
      point: EbPoint,
      state: DijkstraState,
      env: DijkstraPoolEnv,
      onTxValidated: OnTxValidated[F]
  )(using Raise[F, StorageError]): F[EbClosureVerdict[Rejection | EbRefusal, Nothing]] =
    checkEbClosure(
      endorsement,
      transactions,
      utxoStore,
      cache,
      warm,
      point,
      state,
      env,
      onTxValidated
    ).flatMap(ended => ended.record.as(ended.verdict))

  /** The closure re-built after [[initChecks]]: its transactions applied in order, each checked
    * against its reference and the limits ([[goValidate]] with a [[Rebuild]]).
    */
  private def rebuilt[F[_]: Async](
      refs: EbReferences,
      closure: Vector[(LeiosTxHash, Tx[TxLevel.Top, Dijkstra])],
      limits: EbLimits,
      utxoStore: Option[UtxoReadView[F]],
      cache: LeiosTxCache[F],
      warm: Vector[WitnessCheck] => F[Unit],
      point: EbPoint,
      state: DijkstraState,
      env: DijkstraPoolEnv,
      onTxValidated: OnTxValidated[F]
  )(using Raise[F, StorageError]): F[Ended[F, Rejection | EbRefusal]] =
    val protVer = protVerOf(state)
    val rebuild = Rebuild(refs.txRefs.toVector, limits)
    val applied = closure.map(_._2)
    // the keys less those a transaction of this endorser block produces (`endorserBlockKeys`,
    // `Shelley/Leios.hs:151-163`, ouroboros-consensus ee9649b0): an output of one that is on the
    // chain already is not there for the transactions before it
    val keys = MirrorDijkstra.blockInputs(applied)
    val own = MirrorDijkstra.inputs(applied) -- keys
    for
      // only which signatures to verify ahead: the steps are decided on the read after the
      // outputs, as the reference reads its cache (`Shelley/Leios.hs:251-258`,
      // ouroboros-consensus ee9649b0). A transaction tagged in between is reapplied and its
      // warmed verdicts go unused; one untagged in between is applied in full and its
      // signatures verified in place
      early <- cache.lookup
      // the spent outputs and the witnesses' verdicts need nothing of each other: both at once
      (utxo, _) <- Async[F].both(
        UtxoStore.complete(utxoStore, state.utxo -- own, keys),
        warm(closure.collect {
          case (h, tx) if Step.of(early(h), protVer) == Step.Apply => witnessChecks(tx)
        }.flatten)
      )
      cached <- cache.lookup
      decided = closure.map((h, t) => (h, t, Step.of(cached(h), protVer)))
      checked <- goValidateWhile(
        decided,
        state.withUtxo(utxo),
        env,
        Some(rebuild),
        onTxValidated
      )
    yield Ended(
      checked.verdict,
      cache
        .insertLandedTxs(point, checked.validated, TxState.Validated(protVer))
        .whenA(checked.validated.nonEmpty)
    )
