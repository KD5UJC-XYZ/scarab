// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.engine

import cats.data.NonEmptyChain
import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.{Block, PosixClock, TxEnv}
import xyz.kd5ujc.scarab.ledger.era.{
  EraTx,
  IsPhase2Valid,
  Proposals,
  StAnnTx,
  SubmittedEra,
  SubmittedTx,
  Tx,
  TxLevel,
  UTxO
}
import xyz.kd5ujc.scarab.ledger.era.dijkstra.DijkstraTx
import xyz.kd5ujc.scarab.ledger.era.rules.{
  ConwayLedgerRun,
  ConwayMempoolRun,
  ConwayRuleDefect,
  DijkstraClosure,
  DijkstraMempool,
  DijkstraMempoolPredFailure,
  DijkstraMempoolRun,
  DijkstraRebuilderRun,
  DijkstraRuleDefect,
  DijkstraUtxoContext,
  LedgerEnv,
  LedgerMempoolEra,
  LedgerMempoolRun
}
import xyz.kd5ujc.scarab.ledger.state.{Conway, Dijkstra, EraTag, LedgerState, TxIx}
import xyz.kd5ujc.scarab.protocol.StateLayout

/** The ledger's verdict on a transaction at a session's point, by the rules the node runs, for
  * programs that run no node. A transaction is given as its own CBOR, the envelope a submission
  * wraps, whose bytes are hashed and signed as they are. In Dijkstra a submission and a block have
  * forms of their own, and each entry reads its own; its witnesses, its scripts and its size are
  * judged from them. Every failure is reported, as the reference's `applyTx` reports them.
  */
object LedgerEngine:
  /** The verdict on `tx` as a client submits it: MEMPOOL from Conway on, LEDGER before it, in the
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
    val build = point.context.globals.ledger.referenceBuild
    point.era match
      case EngineEra.ToConway(era) =>
        reading(SubmittedTx.read(era, tx, StateLayout.of(build)))(
          Reading.unread,
          (parts, read) => verdict(era, point, parts, read, index)
        )
      case EngineEra.InDijkstra =>
        reading(
          index.fold(DijkstraTx.fromSubmission(tx, build))(_ =>
            DijkstraClosure.deserializeTxForLeios(tx, build)
          )
        )(
          Reading.inEra(None, _),
          read => index.fold(dijkstraSubmitted(point, read))(dijkstraInBlock(point, read, _))
        )

  /** What was `read`, judged, or why it was not. */
  private def reading[L, A](read: => Either[L, A])(
      unread: L => Either[NoVerdict, TxVerdict],
      judge: A => Either[NoVerdict, TxVerdict]
  ): Either[NoVerdict, TxVerdict] =
    caught(_ => NoVerdict.Unreadable(ReaderLimit.Stack))(read).flatMap(
      _.fold(unread, a => caught(NoVerdict.Thrown(_))(judge(a)).flatten)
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
      era: SubmittedEra[E],
      point: Point[E],
      parts: Block.Transaction,
      tx: Tx[TxLevel.Top, E],
      index: Option[TxIx]
  ): Either[NoVerdict, TxVerdict] =
    era match
      case SubmittedEra.Earlier(of) => earlier(of, point, parts, tx, index)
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

  private def dijkstraContext(context: LedgerContext): DijkstraUtxoContext =
    DijkstraUtxoContext(
      context.globals.networkId,
      context.globals.systemStart,
      context.history,
      TxEnv.Validation.All
    )

  /** The transaction annotated against `utxo`, the outputs its rules look up in the point's state,
    * with no script of a transaction before it.
    */
  private def dijkstraAnnotated(
      point: Point[Dijkstra],
      tx: Tx[TxLevel.Top, Dijkstra],
      utxo: UTxO[Dijkstra]
  ): StAnnTx[TxLevel.Top, Dijkstra] =
    val context = point.context
    DijkstraMempoolRun.annotate(
      context.globals.ledger.referenceBuild,
      PosixClock.Forecast(context.globals.systemStart, context.history).posix,
      point.params,
      utxo,
      tx
    )

  private def dijkstraAccepted(
      point: Point[Dijkstra],
      tx: Tx[TxLevel.Top, Dijkstra],
      after: LedgerState[Dijkstra],
      proposals: Proposals[Dijkstra]
  ): Either[NoVerdict, TxVerdict] =
    Right(
      TxVerdict.Accepted(
        Session(point.after(DijkstraMempoolRun.withProposals(after, proposals))),
        EraTx.dijkstra.isValid(tx)
      )
    )

  /** MEMPOOL. Its guard, that an input of the top level is unspent, comes before any stored output
    * is read, as in the reference (`Dijkstra/Rules/Mempool.hs:197-207`, cardano-ledger 8261c3ff and
    * 89d02d31): one that the era does not read is no answer only where LEDGER comes to it.
    */
  private def dijkstraSubmitted(
      point: Point[Dijkstra],
      tx: Tx[TxLevel.Top, Dijkstra]
  ): Either[NoVerdict, TxVerdict] =
    val context = point.context
    val state = point.state.es.ls
    if DijkstraMempool.allInputsAreSpent(state, tx) then
      Refusal.dijkstraMempool(
        NonEmptyChain.one(DijkstraMempoolPredFailure.AllInputsAreSpent[Dijkstra]())
      )
    else
      DijkstraMempoolRun
        .utxoOf(state, tx)
        .leftMap(DijkstraRuleDefect.UtxoState(_))
        .flatMap(utxo =>
          DijkstraMempoolRun.mempool(
            context.globals,
            DijkstraClosure
              .mkMempoolEnv(point.slot.toBigInt, point.params, point.state.es.chainAccount),
            dijkstraAnnotated(point, tx, utxo),
            dijkstraContext(context),
            state,
            state.utxo.gov.cgsProposals,
            context.backend.evaluator,
            context.verdicts,
            context.backend.decoder
          )
        )
        .fold(
          Refusal.dijkstraDefect(tx.id, _),
          _.fold(Refusal.dijkstraMempool, dijkstraAccepted(point, tx, _, _))
        )

  /** LEDGER, on the transaction annotated against the state it is judged on. */
  private def dijkstraInBlock(
      point: Point[Dijkstra],
      tx: Tx[TxLevel.Top, Dijkstra],
      index: TxIx
  ): Either[NoVerdict, TxVerdict] =
    val context = point.context
    val state = point.state.es.ls
    DijkstraMempoolRun
      .utxoOf(state, tx)
      .leftMap(DijkstraRuleDefect.UtxoState(_))
      .flatMap(utxo =>
        DijkstraRebuilderRun.ledger(
          context.globals,
          LedgerEnv[Dijkstra](
            point.slot.toBigInt,
            Some(point.state.epoch),
            index,
            point.params,
            point.state.es.chainAccount
          ),
          dijkstraAnnotated(point, tx, utxo),
          utxo,
          dijkstraContext(context),
          state,
          state.utxo.gov.cgsProposals,
          context.backend.evaluator,
          context.verdicts,
          context.backend.decoder
        )
      )
      .fold(
        Refusal.dijkstraDefect(tx.id, _),
        _.fold(Refusal.dijkstraLedger, dijkstraAccepted(point, tx, _, _))
      )
