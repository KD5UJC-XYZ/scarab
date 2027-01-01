// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.engine

import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.{Block, PosixClock, TxEnv}
import xyz.kd5ujc.scarab.ledger.era.{IsPhase2Valid, SubmittedEra, SubmittedTx, Tx, TxLevel}
import xyz.kd5ujc.scarab.ledger.era.rules.{
  ConwayLedgerRun,
  ConwayMempoolRun,
  ConwayRuleDefect,
  LedgerEnv,
  LedgerMempoolEra,
  LedgerMempoolRun
}
import xyz.kd5ujc.scarab.ledger.state.{Conway, EraTag, TxIx}
import xyz.kd5ujc.scarab.protocol.StateLayout

/** The ledger's verdict on a transaction at a session's point, by the rules the node runs, for
  * programs that run no node. A transaction is given as its own CBOR, the envelope a submission
  * wraps, whose bytes are hashed and signed as they are; its witnesses, its scripts and its size
  * are judged from them. Every failure is reported, as the reference's `applyTx` reports them.
  */
object LedgerEngine:
  /** The verdict on `tx` as a client submits it: MEMPOOL in Conway, LEDGER before it, in the
    * environment `mkMempoolEnv` makes, which has no epoch and the least index. It is the ledger's
    * judgment alone: a node also measures a transaction before, and may correct the validity flag
    * of a peer's.
    */
  def submit(session: Session, tx: Bytes): Either[NoVerdict, TxVerdict] =
    judged(session.point, tx, None)

  /** The verdict on `tx` as the transaction `index` of a block at the session's slot: LEDGER, as
    * LEDGERS runs it. The index is what a registration of a stake credential before Conway keeps in
    * its pointer. What the block itself is judged by (its size, its limits) is not judged.
    */
  def inBlock(session: Session, tx: Bytes, index: TxIx): Either[NoVerdict, TxVerdict] =
    judged(session.point, tx, Some(index))

  private def judged[E <: EraTag](
      point: Point[E],
      tx: Bytes,
      index: Option[TxIx]
  ): Either[NoVerdict, TxVerdict] =
    val layout = StateLayout.of(point.context.globals.ledger.referenceBuild)
    caught(_ => NoVerdict.Unreadable(ReaderLimit.Stack))(
      SubmittedTx.read(point.era, tx, layout)
    ).flatMap(
      _.fold(
        Reading.unread,
        (parts, read) => caught(NoVerdict.Thrown(_))(verdict(point, parts, read, index)).flatten
      )
    )

  /** `body`, with an exhausted stack as `exhausted` and an exception as [[NoVerdict.Thrown]]. So is
    * a library that does not load (`LinkageError`), as the native one of the curves, which is first
    * used in a judgment and which `NonFatal` does not take.
    */
  private[engine] def caught[A](exhausted: StackOverflowError => NoVerdict)(
      body: => A
  ): Either[NoVerdict, A] =
    Either
      .catchOnly[StackOverflowError](
        Either
          .catchOnly[LinkageError](Either.catchNonFatal(body).leftMap(NoVerdict.Thrown(_)))
          .leftMap(NoVerdict.Thrown(_))
          .flatten
      )
      .leftMap(exhausted)
      .flatten

  private def verdict[E <: EraTag](
      point: Point[E],
      parts: Block.Transaction,
      tx: Tx[TxLevel.Top, E],
      index: Option[TxIx]
  ): Either[NoVerdict, TxVerdict] =
    point.era match
      case SubmittedEra.Earlier(era) => earlier(era, point, parts, tx, index)
      case SubmittedEra.InConway =>
        index.fold(conwaySubmitted(point, parts, tx))(conwayInBlock(point, parts, tx, _))

  private def accepted[E <: EraTag](after: Point[E], parts: Block.Transaction): TxVerdict =
    TxVerdict.Accepted(Session(after), IsPhase2Valid.of(parts.isValid))

  /** LEDGER of an era before Conway, whose mempool's rule it is: the two environments differ, and
    * nothing else.
    */
  private def earlier[E <: EraTag](
      era: LedgerMempoolEra[E],
      point: Point[E],
      parts: Block.Transaction,
      tx: Tx[TxLevel.Top, E],
      index: Option[TxIx]
  ): Either[NoVerdict, TxVerdict] =
    val context = point.context
    val slot = point.slot.toBigInt
    val account = point.state.es.chainAccount
    val run = era.run
    val env = index.fold(run.mkMempoolEnv(slot, point.params, account))(ix =>
      LedgerEnv[E](slot, Some(point.state.epoch), ix, point.params, account)
    )
    val judging = LedgerMempoolRun.Judging(
      context.globals,
      context.globals.networkId,
      context.globals.systemStart,
      context.history,
      context.backend.evaluator,
      context.verdicts,
      context.backend.decoder
    )
    run
      .applyTx(judging, env, point.state.es.ls, tx)
      .fold(
        Refusal.earlierDefect(parts.id, _),
        _.fold(
          e => Refusal.earlier(era, e.failures),
          (after, _) => Right(accepted(point.after(after), parts))
        )
      )

  private def conwayJudging(context: LedgerContext): ConwayMempoolRun.Judging =
    ConwayMempoolRun.Judging(
      context.globals,
      context.globals.networkId,
      context.globals.systemStart,
      context.history,
      PosixClock.Forecast(context.globals.systemStart, context.history).posix,
      context.backend.evaluator,
      context.verdicts,
      context.backend.decoder
    )

  private def conwaySubmitted(
      point: Point[Conway],
      parts: Block.Transaction,
      tx: Tx[TxLevel.Top, Conway]
  ): Either[NoVerdict, TxVerdict] =
    ConwayMempoolRun
      .applyTx(
        conwayJudging(point.context),
        ConwayMempoolRun
          .mkMempoolEnv(point.slot.toBigInt, point.params, point.state.es.chainAccount),
        point.state.es.ls,
        tx
      )
      .fold(
        Refusal.conwayDefect(parts.id, _),
        _.fold(
          e => Refusal.conway(e.failures),
          (after, _) => Right(accepted(point.after(after), parts))
        )
      )

  /** LEDGER on the transaction annotated against the state it is judged on, as LEDGERS annotates
    * each of a block.
    */
  private def conwayInBlock(
      point: Point[Conway],
      parts: Block.Transaction,
      tx: Tx[TxLevel.Top, Conway],
      index: TxIx
  ): Either[NoVerdict, TxVerdict] =
    val judging = conwayJudging(point.context)
    val state = point.state.es.ls
    ConwayMempoolRun
      .utxoOf(state, tx)
      .leftMap(ConwayRuleDefect.UtxoState(_))
      .flatMap(utxo =>
        ConwayLedgerRun.ledger(
          judging.globals,
          LedgerEnv[Conway](
            point.slot.toBigInt,
            Some(point.state.epoch),
            index,
            point.params,
            point.state.es.chainAccount
          ),
          judging.annotation(judging.slotToPOSIXTime, point.params, utxo, tx),
          judging.context(TxEnv.Validation.All),
          state,
          judging.evaluator,
          judging.verdicts,
          judging.decoder
        )
      )
      .fold(
        Refusal.conwayDefect(parts.id, _),
        _.fold(Refusal.conway, after => Right(accepted(point.after(after), parts)))
      )
