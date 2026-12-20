// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.data.{NonEmptyChain, NonEmptyVector}
import cats.effect.{Async, Sync}
import cats.mtl.Raise
import cats.syntax.all.*
import cats.{Id, Monad}
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.leios.{EbClosureVerdict, TxState, VersionWord16, WhetherContinue}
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

/** Why rc-2026w49's voter refuses an endorser block whose transactions apply: the checks of the
  * ledger's re-builder that consensus validates it with (`validateEraEndorserBlock`,
  * ouroboros-consensus a65b396b `ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/
  * Shelley/Leios.hs:178-272`; `EbReBuilderInitError`, `EbReBuilderError`,
  * `EbReBuilderFinalizerError`, `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Block/Endorser/
  * ReBuilder.hs:113-150`, cardano-ledger cf400247), and a transaction's own refusal by LEDGER
  * ([[TxInvalid]]). A transaction the node gives no verdict on is its own
  * [[Rejection.DijkstraUnjudged]].
  */
enum EbRefusal:
  /** The references against the state's announcement and `maxEndorserBlockReferencesSize`
    * (`EbReBuilderInitNoAnnouncement`, `EbReBuilderInitEbReferencesSizeTooBig`,
    * `EbReBuilderInitEbAnnouncementHashMismatch`, `...SizeMismatch`,
    * `EbReBuilderInitEbAlreadyApplied`, `EbReBuilderInitEbAnnouncementSlotMismatch`), the EB rule's
    * own failure.
    */
  case Announcement(failure: EbPredFailure[Dijkstra])

  /** The declared sizes' sum, saturated at a `Word32` (supplied), past `maxEndorserBlockTxsSize`
    * (expected).
    */
  case DeclaredTxsSizeTooBig(mismatch: Mismatch[RelLTEQ, Long])

  /** The transaction at `index` does not apply: LEDGER's failures on it, in the order the judgment
    * reports them (`EbReBuilderTxError txIx (DijkstraEbReBuilderTxError failures)`,
    * `ReBuilder.hs:144, 187-190, 357-359`, which consensus reports as `EndorsedTxInvalid ix err`,
    * ouroboros-consensus a65b396b `Shelley/Leios.hs:252, 279-281`). The index is the transaction's
    * position in the endorser block (`Map.size ebrbsTxs`, `ReBuilder.hs:300-301`), which LEDGER's
    * environment does not carry (`ledgerIx = minBound`, `:397`).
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
    * `decodeEndorserBlock`, ouroboros-consensus a65b396b
    * `ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Leios.hs:116-130,
    * 196-198`).
    */
  case UndecodableReferences(cause: xyz.kd5ujc.scarab.ledger.LedgerDecodeError)

  /** The stored transaction `tx` does not decode as an endorser block's transaction (the same
    * `InvalidEndorserBlock`, of the transaction's `DecoderError`).
    */
  case UndecodableTx(tx: LeiosTxHash, cause: EraTxError)

  def message: String = this match
    case Announcement(f) => s"not the announced endorser block: $f"
    case DeclaredTxsSizeTooBig(m) =>
      s"declared transactions of ${m.supplied} bytes, at most ${m.expected}"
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

/** The check a voter runs on an endorser block's closure before it votes (`validateEbClosure`,
  * `ouroboros-consensus/src/ouroboros-consensus/LeiosVoting.hs:446-565`, ouroboros-consensus
  * 2416493b): the closure's transactions, read back from the store and decoded as an endorser block
  * holds them, applied in order with `Intervene` to the announcing block's ledger state, at the
  * endorser block's slot, which is its announcer's: the state they meet if a later block certifies
  * the endorser block. A transaction the node's [[LeiosTxCache]] holds as validated under the major
  * protocol version of that state is reapplied, only its state-dependent checks run again
  * (`reapplyTx`, `:511-518`); every other one is applied in full (`applyTx`, `:519-542`), and those
  * that apply are recorded in the cache as validated under that version, also when a later one
  * sinks the closure (`recordValidated`, `abandon`, `:544-565`). The cache's key is the full major
  * version at rc-2026w49 (`protocolVersion`, ouroboros-consensus a65b396b `Shelley/Leios.hs:212,
  * 221-223, 257`), where 2416493b keyed it on the version modulo 2.
  */
object LeiosClosureCheck:

  /** How a closure's transaction is taken (`decide`, `LeiosVoting.hs:495-502` at 2416493b; the
    * cached flag of `validateEraEndorserBlock`, ouroboros-consensus a65b396b
    * `Shelley/Leios.hs:212-214, 264-268`).
    */
  enum Step derives CanEqual:
    /** The cache holds it as validated under the state's major version: supplied as validated,
      * LEDGER without the static checks.
      */
    case Reapply

    /** Anything else: supplied as it is, LEDGER with every check. */
    case Apply

    /** The validation LEDGER runs the transaction with (`ReBuilder.hs:302-312`, cardano-ledger
      * cf400247).
      */
    def validation: TxEnv.Validation = this match
      case Reapply => TxEnv.Validation.NonStatic
      case Apply   => TxEnv.Validation.All

  object Step:
    /** `decide` of a transaction against the cache's `cached` under `protVer` (`== SJust
      * (TxValidated protocolVersion)`, `Leios/Voting.hs:472-474` at ouroboros-consensus a65b396b).
      */
    def of(cached: Option[LeiosTxCache.State], protVer: VersionWord16): Step =
      if cached == Some(TxState.Validated(protVer)) then Reapply else Apply

  /** What [[goValidate]] reached: the verdict, and the transactions it validated in full that
    * applied, each with its offset in the body, which the cache records (`newly`).
    */
  final case class Checked(
      verdict: EbClosureVerdict[Rejection | EbRefusal, Nothing],
      validated: Vector[(Int, LeiosTxHash)]
  )

  /** What the re-builder holds a closure to (`EbReBuilderState`, `ReBuilder.hs:97-111`,
    * cardano-ledger 8261c3ff): the references, each transaction's hash and declared size in order,
    * and the endorser block's limits of the state's parameters.
    */
  final case class Rebuild(
      references: Vector[(LeiosTxHash, Unsigned[W32])],
      limits: EbLimits
  )

  /** The endorser block's limits (`ppMaxEndorserBlockReferencesSizeL`,
    * `ppMaxEndorserBlockTxsSizeL`, `ppMaxEndorserBlockExUnitsL`,
    * `ppMaxRefScriptSizePerEndorserBlockL`, `Dijkstra/PParams.hs`, cardano-ledger cf400247).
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

  /** `mkInitEbReBuilderStateDijkstra` 's checks (`ReBuilder.hs:204-252`, cardano-ledger cf400247),
    * the first failure the refusal: an announcement in the state (`EbReBuilderInitNoAnnouncement`),
    * the references' size at most `maxEndorserBlockReferencesSize`, their hash and size the
    * announced ones, the announced endorser block not applied, the announcement's slot the state's
    * last tick (`lastTickSlot`), then the declared sizes' sum, saturated at a `Word32`
    * (`:246-252`), at most `maxEndorserBlockTxsSize`.
    */
  def initChecks(
      announced: Option[EbAnnouncement],
      lastTickSlot: SlotNo,
      references: EbReferences,
      pp: PParams[Dijkstra],
      limits: EbLimits
  ): Either[EbRefusal, Unit] =
    val word32 = (BigInt(1) << 32) - 1
    val declared =
      references.txRefs.toVector.foldLeft(BigInt(0))((sum, ref) => sum + ref._2.value).min(word32)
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
      _ <- Either.cond(
        declared <= BigInt(limits.txs),
        (),
        EbRefusal.DeclaredTxsSizeTooBig(Mismatch(declared.toLong, limits.txs))
      )
    yield ()

  /** The state `nes` ticked to `slot` by Dijkstra's TICK: the base [[LeiosPrevalidation]] checks a
    * closure's transactions on before the block that announces it is selected. The voter ticks
    * nothing: it checks a closure on the announcing block's own state, the endorser block's slot
    * being its announcer's (`validateEraEndorserBlock`, ouroboros-consensus d6856cd1
    * `ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Leios.hs:200-219`).
    */
  def ticked(
      rules: Globals,
      nes: NewEpochState[Dijkstra],
      slot: SlotNo
  ): Either[TickFailure, DijkstraState] =
    Sts(Tick.sts[Dijkstra](using ShelleyBasedEra.SDijkstra))(rules, (), nes, slot)
      .map(DijkstraState.of)

  /** `protocolVersion = toVersionWord16 . pvMajor` of the state's parameters
    * (`Shelley/Leios.hs:221-223` at ouroboros-consensus a65b396b).
    */
  def protVerOf(state: DijkstraState): VersionWord16 =
    VersionWord16.toVersionWord16(state.protocolMajor)

  /** `goValidate` (`LeiosVoting.hs:504-542` at 2416493b): each transaction of the closure, in its
    * order, on the state the ones before it left, at the slot and in the context of `env`, by
    * Dijkstra's LEDGER as rc-2026w49's re-builder applies it (`snocTxEbReBuilderDijkstra`,
    * `ReBuilder.hs:298-315`, cardano-ledger cf400247; [[DijkstraState.rebuild]]) with its step's
    * validation ([[Step.validation]]). The first that does not apply ends the check, LEDGER's
    * failures and its position the verdict ([[EbRefusal.TxInvalid]]; `abandon`, `:555-557` at
    * 2416493b); one the node gives no verdict on ([[Rejection.DijkstraUnjudged]]) ends it as well,
    * and no vote is cast for the block. A valid closure counts the transactions reapplied and those
    * applied (`EbClosureValid`).
    *
    * With a [[Rebuild]], as rc-2026w49's `go` over `snocTxEbReBuilder` (ouroboros-consensus
    * a65b396b `Shelley/Leios.hs:227-252`): after each transaction applies, its reference and the
    * endorser block's limits ([[snoc]]), and after the last, a reference with no transaction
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

  /** [[goValidate]] that asks `whetherContinue` before each transaction, as rc-2026w49's `go` does
    * ([[walk]]): once it answers [[WhetherContinue.StopValidating]] the check ends with
    * [[EbClosureVerdict.Stopped]] and the transactions validated in full so far, which the cache
    * records as on any other end (`finish`, ouroboros-consensus a65b396b
    * `ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Leios.hs:254-258`).
    */
  def goValidateWhile[F[_]: Sync](
      closure: Vector[(LeiosTxHash, Tx[TxLevel.Top, Dijkstra], Step)],
      state: DijkstraState,
      env: DijkstraPoolEnv,
      rebuild: Option[Rebuild],
      whetherContinue: F[WhetherContinue]
  ): F[Checked] =
    walk(closure, At.start(state), whetherContinue)((at, entry, index) =>
      // each transaction on the blocking pool, as the whole check is where nothing asks
      Sync[F].blocking(applied(env, rebuild, at, entry, index))
    ).map {
      case Walked.Through(at)    => finished(closure, rebuild, Right(at))
      case Walked.Refused(stop)  => finished(closure, rebuild, Left(stop))
      case Walked.Stopped(at, _) => Checked(EbClosureVerdict.Stopped, at.validated)
    }

  /** How a [[walk]] ended: past its last item at `at`, at an item `step` refused, or stopped before
    * the `next` th item at `at`.
    */
  enum Walked[+E, +A]:
    case Through(at: A)
    case Refused(refusal: E)
    case Stopped(at: A, next: Int)

  /** `go` 's walk over a closure (ouroboros-consensus a65b396b `ouroboros-consensus-cardano/src/
    * shelley/Ouroboros/Consensus/Shelley/Leios.hs:226-252`): before each item, and not after the
    * last, `whetherContinue` is asked, and the walk stops where it answers
    * [[WhetherContinue.StopValidating]]; otherwise the item is taken by `step` on what the ones
    * before it reached, until the first refusal.
    */
  def walk[F[_]: Monad, X, E, A](items: Vector[X], start: A, whetherContinue: F[WhetherContinue])(
      step: (A, X, Int) => F[Either[E, A]]
  ): F[Walked[E, A]] =
    Monad[F].tailRecM((start, 0)) { (at, index) =>
      items.lift(index) match
        case None => Monad[F].pure(Right(Walked.Through(at)))
        case Some(item) =>
          whetherContinue.flatMap {
            case WhetherContinue.StopValidating =>
              Monad[F].pure(Right(Walked.Stopped(at, index)))
            case WhetherContinue.ContinueValidating =>
              step(at, item, index).map {
                case Left(refusal) => Right(Walked.Refused(refusal))
                case Right(next)   => Left((next, index + 1))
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
    * (`snocTxEbReBuilderDijkstra`, `ReBuilder.hs:309-330`, cardano-ledger 8261c3ff): a cached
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

  /** `lookupEbReference` and `validateClaimedSizeAndHash` (`ReBuilder.hs:330-338, 381-387`,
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

  /** `validateBlockLimits` (`ReBuilder.hs:373-380`, `Conway/BlockBody.hs:39-50`,
    * `Dijkstra/Rules/EbLedgers.hs:284-315`, cardano-ledger 8261c3ff): wrapping `Word32` transaction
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

  /** `snocTxEbReBuilderDijkstra` 's reference and block-limit checks (`ReBuilder.hs:317-328`,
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

  /** `validateEraEndorserBlock` (ouroboros-consensus d6856cd1
    * `ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Leios.hs:200-214`) of the
    * endorser block at `point` as the store holds it: the bytes of its references, `endorsement`,
    * and of the transactions they name, in order, each with the hash of the reference it is stored
    * under, `transactions`. It is checked on `state`, the announcing block's own, which no tick
    * moves since the endorser block's slot is its announcer's (`:218-219`): the references, then
    * each transaction, decoded (`decodeEndorserBlock`, `:117-129`), the first that does not decode
    * an [[EbRefusal]] (`InvalidEndorserBlock`, `:202`); the re-builder's first checks
    * ([[initChecks]], `mkInitEbReBuilderState`, `:207-208`); then the stored outputs every
    * transaction's inputs name read from `utxoStore` (`readTables` of `endorserBlockKeys`, `:205`);
    * then each transaction's step decided against one read of `cache` under the state's major
    * version (`lookupTxCache`, `:210-212`), [[goValidate]] asking `whetherContinue` before each
    * transaction ([[goValidateWhile]]), and the transactions it validated in full recorded in
    * `cache` in one update, whatever the verdict, also when it stopped (`finish`, `:254-258`).
    *
    * The body and closure are read before it, as the reference's voter reads them before it times
    * the check (`Ouroboros/Consensus/Leios/Voting.hs:427-433`), so the check reads only the stored
    * outputs and the cache, and no verdict of it is [[EbClosureVerdict.Unreadable]].
    *
    * While the outputs are read, `warm` is given the witness signature checks ([[witnessChecks]])
    * of the transactions an earlier read of `cache` would apply in full (a reapplied one checks no
    * witness), so that a node verifies them in parallel ahead of the sequential application and
    * `env` 's verdicts hand them over ([[VerificationCache.warmWitnesses]]). The verdicts are the
    * same: the order of the application, the first refusal and the transactions validated do not
    * depend on `warm`, only how long the check takes.
    */
  def validateEbClosure[F[_]: Async](
      endorsement: Bytes,
      transactions: Vector[(LeiosTxHash, Bytes)],
      utxoStore: Option[UtxoReadView[F]],
      cache: LeiosTxCache[F],
      warm: Vector[WitnessCheck] => F[Unit],
      point: EbPoint,
      state: DijkstraState,
      env: DijkstraPoolEnv,
      whetherContinue: F[WhetherContinue]
  )(using Raise[F, StorageError]): F[EbClosureVerdict[Rejection | EbRefusal, Nothing]] =
    val limits = EbLimits.of(state.parameters)
    val decoded = for
      refs <- EbReferences.decode(endorsement).leftMap(EbRefusal.UndecodableReferences(_))
      closure <- transactions.traverse((txh, bytes) =>
        DijkstraClosure
          .deserializeTxForLeios(bytes)
          .bimap(EbRefusal.UndecodableTx(txh, _), txh -> _)
      )
      // the state's last tick is the announcing block's slot, the endorser block's
      _ <- initChecks(
        state.ls.lastEbAnnouncement,
        SlotNo.fromUnsigned(point.slot.toBigInt.longValue),
        refs,
        state.parameters,
        limits
      )
    yield (refs, closure)
    decoded.fold(
      refusal => Async[F].pure(EbClosureVerdict.Invalid(refusal)),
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
          whetherContinue
        )
    )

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
      whetherContinue: F[WhetherContinue]
  )(using Raise[F, StorageError]): F[EbClosureVerdict[Rejection | EbRefusal, Nothing]] =
    val protVer = protVerOf(state)
    val rebuild = Rebuild(refs.txRefs.toVector, limits)
    for
      // only which signatures to verify ahead: the steps are decided on the read after the
      // outputs, as the reference reads its cache (`LeiosVoting.hs:483-489`,
      // ouroboros-consensus 2416493b). A transaction tagged in between is reapplied and its
      // warmed verdicts go unused; one untagged in between is applied in full and its
      // signatures verified in place
      early <- cache.lookup
      // the spent outputs and the witnesses' verdicts need nothing of each other: both at once
      (utxo, _) <- Async[F].both(
        UtxoStore.complete(utxoStore, state.utxo, MirrorDijkstra.inputs(closure.map(_._2))),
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
        whetherContinue
      )
      _ <- cache
        .insertLandedTxs(point, checked.validated, TxState.Validated(protVer))
        .whenA(checked.validated.nonEmpty)
    yield checked.verdict
