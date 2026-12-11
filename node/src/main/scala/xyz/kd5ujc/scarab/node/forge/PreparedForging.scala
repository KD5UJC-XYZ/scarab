// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.forge

import cats.effect.Async
import cats.mtl.Raise
import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.leios.CertifyDecision
import xyz.kd5ujc.scarab.ledger.{PosixClock, StorageError, VrfCert}
import xyz.kd5ujc.scarab.ledger.state.{Dijkstra, NewEpochState}
import xyz.kd5ujc.scarab.network.LocalTxMonitorServer.TxMeasure
import xyz.kd5ujc.scarab.node.mempool.*
import xyz.kd5ujc.scarab.protocol.{ChainSync, Era}
import xyz.kd5ujc.scarab.storage.UtxoReadView

private[forge] object PreparedForging:
  export PreparedTxs.Boundary

  final case class Selection(
      body: BlockBuilder.Assembly,
      withheld: Withheld,
      decision: Option[CertifyDecision]
  )

  /** The transactions the selection had no verdict on, which leave the pool once the attempt
    * counts: by body identifier, or, for a selection Shelley through Babbage prepared ahead of the
    * slot, by admission ticket, so that a replacement admitted since keeps its place
    * ([[Mempool.withdrawTickets]]).
    */
  enum Withheld:
    case ById(reasons: Map[Bytes, Rejection])
    case ByTicket(reasons: Map[Mempool.Ticket, Rejection])

  /** How the selection was filled, which the trace at signing reports (`ForgePrepared`,
    * `ForgePreparedPartial` and `ForgeUnprepared`).
    */
  enum Filled:
    /** Ahead of the slot, to ticket `last`, keeping `count` transactions. */
    case Ahead(last: Long, full: Boolean, count: Int)

    /** Not at all: a certifying block without its closure carries no transaction. */
    case Empty

    /** At slot onset, the selection ahead of it abandoned ([[EarlierSnapshots.Selection.AtOnset]]):
      * signed as an unprepared slot is.
      */
    case AtOnset

  sealed trait LookedAhead:
    def slot: BigInt
    def generation: Long
    def inputs: EpochInputs

  final case class NotLeading(slot: BigInt, generation: Long, inputs: EpochInputs)
      extends LookedAhead

  final case class Prepared(
      slot: BigInt,
      prev: ChainSync.Point,
      generation: Long,
      inputs: EpochInputs,
      proof: VrfCert,
      ledger: Forger.Ticked,
      selection: Selection,
      filled: Filled
  ) extends LookedAhead

/** Fill a prepared selection in ticket order. The wait for new tickets is interruptible by a tip
  * change or slot onset. A reapplication in flight finishes. `prepareForging.fill` in consensus
  * d6856cd1 `NodeKernel/Forge.hs:447-475`.
  */
private[forge] final class PreparedForging[F[_]: Async](
    mempool: Mempool[F],
    store: Option[UtxoReadView[F]],
    environment: F[MempoolEnv]
):
  import PreparedForging.*

  type Result = (Selection, Filled)

  def conway(
      slot: BigInt,
      ledger: ConwayPoolLedger,
      clock: PosixClock,
      boundary: F[Option[Boundary]],
      changed: F[Boundary]
  )(using Raise[F, StorageError]): F[Option[Result]] =
    environment.flatMap { env =>
      val poolEnv = ConwayPoolEnv.of(env, slot, clock)
      fill(
        PreparedTxs(
          ConwayRevalidation(ledger),
          BlockBuilder.Limits.of(ledger.params).capacity,
          EbMeasure.zero
        ),
        boundary,
        changed
      )((done, chunk) =>
        val reads = chunk.map(_.held.in)
        ForgingSnapshot
          .complete(store, done.ledger.utxo, reads, None)
          .flatMap { u =>
            Async[F].blocking(
              MempoolState
                .conwayRevalidated(chunk, done.copy(ledger = done.ledger.withUtxo(u)), poolEnv)
            )
          }
          .map(next => next -> next.kept.drop(done.kept.size).map(_._1))
      ) { pt =>
        val done = pt.state
        val body = BlockBuilder.Assembly.InPraos(
          Era.Conway,
          BlockBuilder.body(done.kept.map((_, a) => BlockBuilder.piece(a)))
        )
        val kept = done.kept.map(_._1)
        (
          Selection(body, Withheld.ById(done.withheld.map((e, r) => e.id -> r).toMap), None),
          Filled.Ahead(pt.lastTicket, pt.full, kept.size)
        )
      }
    }

  def dijkstra(
      slot: BigInt,
      parent: DijkstraParent[?],
      ledger: NewEpochState[Dijkstra],
      clock: PosixClock,
      decision: CertifyDecision,
      block: TxMeasure,
      eb: EbMeasure,
      boundary: F[Option[Boundary]],
      changed: F[Boundary]
  )(using Raise[F, StorageError]): F[Option[Result]] =
    environment.flatMap { env =>
      val poolEnv = DijkstraPoolEnv.of(env, slot).copy(clock = clock)
      fill(
        PreparedTxs(DijkstraRevalidation.from(DijkstraState.of(ledger)), block, eb),
        boundary,
        changed
      )((done, chunk) =>
        val reads = chunk.collect { case e @ Entry(Held.InDijkstra(_), _, _, _) => e.held.in }
        ForgingSnapshot
          .complete(store, done.state.utxo, reads, None)
          .flatMap { u =>
            Async[F].blocking(
              MempoolState
                .dijkstraRevalidated(chunk, done.copy(state = done.state.withUtxo(u)), poolEnv)
            )
          }
          .map(next => next -> next.kept.drop(done.kept.size).map(_._1))
      ) { pt =>
        val snapshot = DijkstraSnapshots.snapshotOf(pt.state.kept, pt.state.withheld)
        val split = BlockBuilder.partition(snapshot, block, eb)
        val certificate = decision match
          case CertifyDecision.Certify(c, _)               => Some(c)
          case CertifyDecision.CertifyWithoutClosure(c, _) => Some(c)
          case CertifyDecision.NothingAnnounced | CertifyDecision.TooEarly(_, _) |
              CertifyDecision.NoCertificate(_, _) =>
            None
        val body = BlockBuilder.Assembly.dijkstra(
          split.ranking.transactions,
          certificate,
          split.endorsing(slot, parent.protVer)
        )
        val kept = pt.state.kept.map(_._1)
        (
          Selection(body, Withheld.ById(snapshot.withheld), Some(decision)),
          Filled.Ahead(pt.lastTicket, pt.full, kept.size)
        )
      }
    }

  private def fill[S](initial: PreparedTxs[S], boundary: F[Option[Boundary]], changed: F[Boundary])(
      extend: (S, Vector[Entry]) => F[(S, Vector[Entry])]
  )(finish: PreparedTxs[S] => Result): F[Option[Result]] =
    PreparedTxs.collect(initial, mempool, boundary, changed)(extend).map(_.map(finish))
