// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.forge

import cats.effect.Async
import cats.mtl.{Handle, Raise}
import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.leios.CertifyDecision
import xyz.kd5ujc.scarab.ledger.{
  ChainError,
  DijkstraBlockDefect,
  NodeError,
  PosixClock,
  StorageError,
  VrfCert
}
import xyz.kd5ujc.scarab.ledger.era.rules.LeiosClosureDefect
import xyz.kd5ujc.scarab.ledger.state.{Dijkstra, NewEpochState}
import xyz.kd5ujc.scarab.network.Fibers
import xyz.kd5ujc.scarab.network.LocalTxMonitorServer.TxMeasure
import xyz.kd5ujc.scarab.node.Fatal
import xyz.kd5ujc.scarab.node.mempool.*
import xyz.kd5ujc.scarab.protocol.{ChainSync, Era}
import xyz.kd5ujc.scarab.storage.UtxoReadView

private[forge] object PreparedForging:
  export PreparedTxs.Boundary

  final case class Selection(body: BlockBuilder.Assembly, certification: Option[Certification])

  /** The transactions a selection had no verdict on, which leave the pool once the attempt counts:
    * by body identifier, or, for a selection prepared ahead of the slot, by admission ticket, so
    * that a replacement admitted since keeps its place ([[Mempool.withdrawTickets]]).
    */
  enum Withheld:
    case ById(reasons: Map[Bytes, Rejection])
    case ByTicket(reasons: Map[Mempool.Ticket, Rejection])

    def isEmpty: Boolean = this match
      case ById(reasons)     => reasons.isEmpty
      case ByTicket(reasons) => reasons.isEmpty

    /** They leave `pool` with their reasons. */
    def withdrawFrom[F[_]](pool: Mempool[F])(using
        Raise[F, StorageError]
    ): F[Vector[(Entry, Rejection)]] = this match
      case ById(reasons)     => pool.withdraw(reasons)
      case ByTicket(reasons) => pool.withdrawTickets(reasons)

  /** How the selection was filled, which the trace at signing reports (`ForgePrepared`,
    * `ForgePreparedPartial` and `ForgeUnprepared`), with the transactions it had no verdict on,
    * named as that filling knows them ([[withdrawal]]).
    */
  enum Filled:
    /** Ahead of the slot, to ticket `last`, keeping `count` transactions; the admissions it had no
      * verdict on are `withheld` by their tickets.
      */
    case Ahead(last: Long, full: Boolean, count: Int, withheld: Map[Mempool.Ticket, Rejection])

    /** Not at all: a block whose closure's application was cut short carries no transaction
      * ([[Certification.CutShort]]).
      */
    case Empty

    /** At slot onset, the selection ahead of it abandoned ([[EarlierSnapshots.Selection.AtOnset]]):
      * signed as an unprepared slot is, and what it withholds named by body identifier, as that
      * slot's selection names it.
      */
    case AtOnset(withheld: Map[Bytes, Rejection])

    /** How what the selection withheld leaves the pool. */
    def withdrawal: Withheld = this match
      case Ahead(_, _, _, withheld) => Withheld.ByTicket(withheld)
      case Empty                    => Withheld.ById(Map.empty)
      case AtOnset(withheld)        => Withheld.ById(withheld)

  object Filled:
    /** `prepared` filled ahead of the slot, keeping `count` transactions and withholding the
      * admissions `withheld`.
      */
    def ahead(prepared: PreparedTxs[?], count: Int, withheld: Vector[(Entry, Rejection)]): Filled =
      Ahead(
        prepared.lastTicket,
        prepared.full,
        count,
        withheld.iterator.map((entry, reason) => Mempool.Ticket.of(entry) -> reason).toMap
      )

  /** What became of the closure of a certified endorser block by the time the block is needed. */
  private enum Closure:
    case NotHeld
    case NotApplicable(cause: NodeError)
    case Interrupted(by: Boundary)
    case Applied(after: NewEpochState[Dijkstra])

  private object Closure:
    /** The outcome of an application that ended. A closure gone from the store since it was looked
      * up is not held.
      */
    def of(applied: Either[NodeError, NewEpochState[Dijkstra]]): Closure = applied match
      case Right(after) => Applied(after)
      case Left(
            ChainError
              .DijkstraBlock(_, DijkstraBlockDefect.Closure(_: LeiosClosureDefect.Missing))
          ) =>
        NotHeld
      case Left(cause) => NotApplicable(cause)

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
        (Selection(body, None), Filled.ahead(pt, done.kept.size, done.withheld))
      }
    }

  /** The Dijkstra block of `slot` prepared on `parent` until `changed` (`prepareBlock`,
    * ouroboros-consensus ee9649b0
    * `ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/NodeKernel/Forge.hs:636-674`).
    * It certifies only an endorser block whose closure the node holds and applies in time. Without
    * a certificate, without the closure, or if the closure does not apply, it is an ordinary block.
    * If the slot begins while the closure applies, it certifies with no transactions. None once the
    * tip is another.
    *
    * @param tick
    *   The parent's state after the closure, ticked to `slot`.
    */
  def ahead[S](
      slot: BigInt,
      slotMillis: BigInt,
      parent: DijkstraParent[S],
      clock: PosixClock,
      certifying: LeiosCertifying[F, S],
      tick: NewEpochState[Dijkstra] => Either[NodeError, NewEpochState[Dijkstra]],
      block: TxMeasure,
      eb: EbMeasure,
      boundary: F[Option[Boundary]],
      changed: F[Boundary]
  )(using Raise[F, StorageError], Raise[F, Fatal]): F[Option[Result]] =
    def ordinary(certification: Certification) =
      dijkstra(slot, parent, parent.ticked, clock, certification, block, eb, boundary, changed)
    DijkstraForge.decide(slot, slotMillis, parent, certifying).flatMap {
      case why @ (CertifyDecision.NothingAnnounced | _: CertifyDecision.TooEarly |
          _: CertifyDecision.NoCertificate) =>
        ordinary(Certification.Declined(why))
      case CertifyDecision.Certify(cert, point) =>
        certifying
          .closureHeld(point)
          .ifM(
            inTime(
              certifying
                .closed(parent.chain, parent.tip, parent.unticked, point, slot)
                .flatMap(closed => Async[F].delay(closed.flatMap(tick))),
              boundary,
              changed
            ),
            Async[F].pure(Closure.NotHeld)
          )
          .flatMap {
            case Closure.Applied(after) =>
              dijkstra(
                slot,
                parent,
                after,
                clock,
                Certification.Certifying(cert, point),
                TxMeasure.zero,
                eb,
                boundary,
                changed
              )
            case Closure.NotHeld              => ordinary(Certification.NotHeld(point))
            case Closure.NotApplicable(cause) => ordinary(Certification.NotApplicable(point, cause))
            case Closure.Interrupted(Boundary.Tip) => Async[F].pure(None)
            case Closure.Interrupted(Boundary.Slot) =>
              Async[F].pure(
                Some(
                  Selection(
                    BlockBuilder.Assembly.dijkstra(Vector.empty, Some(cert)),
                    Some(Certification.CutShort(cert, point))
                  ) -> Filled.Empty
                )
              )
          }
    }

  /** `application` of a held closure and the tick after it, one step that the slot's onset or a new
    * tip cuts short (`timeout`, `NodeKernel/Forge.hs:656-664` at ee9649b0): a boundary already
    * reached leaves it no time. An application cut short is cancelled and not waited for, since a
    * blocking step ends only by itself; its fiber ends with a value (FIB-2).
    */
  private def inTime(
      application: Raise[F, StorageError] ?=> F[Either[NodeError, NewEpochState[Dijkstra]]],
      boundary: F[Option[Boundary]],
      changed: F[Boundary]
  )(using Raise[F, StorageError]): F[Closure] =
    val F = Async[F]
    val applying: F[Either[Throwable, Either[StorageError, Closure]]] =
      F.defer(
        Handle
          .allow[StorageError](application.map(a => Closure.of(a).asRight[StorageError]))
          .rescue(e => F.pure(Left(e)))
      ).attempt
    boundary.flatMap {
      case Some(reached) => F.pure(Closure.Interrupted(reached))
      case None =>
        F.uncancelable { poll =>
          poll(F.racePair(changed, applying)).flatMap {
            case Left((reached, running)) =>
              F.start(running.cancel) *> poll(reached.embedNever).map(Closure.Interrupted(_))
            case Right((waiting, ended)) =>
              waiting.cancel *> poll(ended.embedNever)
                .flatMap(F.fromEither)
                .flatMap(Fibers.land(_))
          }
        }
    }

  def dijkstra(
      slot: BigInt,
      parent: DijkstraParent[?],
      ledger: NewEpochState[Dijkstra],
      clock: PosixClock,
      certification: Certification,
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
        val snapshot = DijkstraSnapshots.snapshotOf(pt.state.kept, Vector.empty)
        val split = BlockBuilder.partition(snapshot, block, eb)
        val body = BlockBuilder.Assembly.dijkstra(
          split.ranking.transactions,
          certification.certificate,
          split.endorsing(slot, parent.protVer)
        )
        (
          Selection(body, Some(certification)),
          Filled.ahead(pt, pt.state.kept.size, pt.state.withheld)
        )
      }
    }

  private def fill[S](initial: PreparedTxs[S], boundary: F[Option[Boundary]], changed: F[Boundary])(
      extend: (S, Vector[Entry]) => F[(S, Vector[Entry])]
  )(finish: PreparedTxs[S] => Result): F[Option[Result]] =
    PreparedTxs.collect(initial, mempool, boundary, changed)(extend).map(_.map(finish))
