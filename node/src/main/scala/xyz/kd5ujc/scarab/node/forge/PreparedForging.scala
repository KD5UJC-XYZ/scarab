// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.forge

import cats.effect.Async
import cats.mtl.{Handle, Raise}
import cats.syntax.all.*
import scala.concurrent.duration.FiniteDuration
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.leios.CertifyDecision
import xyz.kd5ujc.scarab.ledger.{NodeError, PosixClock, StorageError, VrfCert}
import xyz.kd5ujc.scarab.ledger.state.{Dijkstra, NewEpochState}
import xyz.kd5ujc.scarab.network.Fibers
import xyz.kd5ujc.scarab.network.LocalTxMonitorServer.TxMeasure
import xyz.kd5ujc.scarab.node.Fatal
import xyz.kd5ujc.scarab.node.mempool.*
import xyz.kd5ujc.scarab.protocol.{ChainSync, Era}

private[forge] object PreparedForging:
  /** What ends the application of a closure: the onset of the block's slot, or that what the block
    * was made for was replaced.
    */
  enum Boundary:
    case Slot, Replaced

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

  object Withheld:
    /** `reasons` by the bodies of their admissions, as a block without a prepared one names them.
      */
    def byId(reasons: Map[Mempool.Ticket, Rejection]): Withheld =
      ById(reasons.map((ticket, reason) => ticket.id -> reason))

  /** How the selection was filled ahead of the slot, which the trace at signing reports
    * (`ForgePrepared` and `ForgePreparedPartial`), with the transactions it had no verdict on.
    */
  enum Filled:
    /** From the pool's snapshot of the slot, `count` transactions in the block and its endorser
      * block; `partial` where the slot's onset cut the snapshot short.
      */
    case Ahead(partial: Boolean, count: Int, withheld: Map[Mempool.Ticket, Rejection])

    /** Not at all: a block whose closure's application was cut short carries no transaction
      * ([[Certification.CutShort]]).
      */
    case Empty

    /** How what the selection withheld leaves the pool. */
    def withdrawal: Withheld = this match
      case Ahead(_, _, withheld) => Withheld.ByTicket(withheld)
      case Empty                 => Withheld.ById(Map.empty)

  /** What became of the closure of a certified endorser block by the time the block is needed. */
  private enum Closure:
    case NotHeld
    case NotApplicable(cause: NodeError)
    case Interrupted(by: Boundary)
    case Applied(after: NewEpochState[Dijkstra])

  private object Closure:
    /** The outcome of an application that ended. */
    def of(applied: Either[NodeError, NewEpochState[Dijkstra]]): Closure =
      applied.fold(NotApplicable(_), Applied(_))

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

/** The transactions of a block prepared ahead of its slot: the pool's snapshot of the slot, taken
  * once, within the time left to the slot's onset (`snapshotMempoolTxs` of `prepareBlock`,
  * ouroboros-consensus ee9649b0
  * `ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/NodeKernel/Forge.hs:722-750`).
  * A transaction that arrives later waits for the next block.
  *
  * @param left
  *   The time left to the onset of a slot, by the wall clock, not positive once it has passed. The
  *   snapshot counts it down on the monotonic clock, so that a step of the wall clock changes no
  *   snapshot in progress, as in the reference (`:739`, and `Util/TimeBoundedLoop.hs`).
  */
private[forge] final class PreparedForging[F[_]: Async](
    conwaySnapshots: ConwaySnapshots[F],
    dijkstraSnapshots: DijkstraSnapshots[F]
):
  import PreparedForging.*

  type Result = (Selection, Filled)

  def conway(
      slot: BigInt,
      tip: ChainSync.Point,
      ledger: ConwayPoolLedger,
      clock: PosixClock,
      left: F[FiniteDuration]
  )(using Raise[F, StorageError]): F[Result] =
    left.flatMap(conwaySnapshots.forSlot(ledger, tip, slot, clock, _)).map { snapshot =>
      val taken = BlockBuilder.take(snapshot, BlockBuilder.Limits.of(ledger.params).capacity)
      val body = BlockBuilder.Assembly.InPraos(
        Era.Conway,
        BlockBuilder.body(taken.map(h => BlockBuilder.piece(h.admitted)))
      )
      (Selection(body, None), Filled.Ahead(snapshot.partial, taken.size, snapshot.withheld))
    }

  /** The Dijkstra block of `slot` prepared on `parent` until `changed` (`prepareBlock`,
    * ouroboros-consensus ee9649b0
    * `ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/NodeKernel/Forge.hs:636-674`).
    * It certifies only an endorser block whose closure the node holds and applies in time. Without
    * a certificate, without the closure, or if the closure does not apply, it is an ordinary block.
    * If the slot begins while the closure applies, it certifies with no transactions. None if
    * `changed` says that what it was prepared for was replaced.
    *
    * @param tick
    *   The parent's state after the closure, ticked to `slot`.
    * @param eb
    *   The endorser block's room on the state the transactions are taken on, asked just before they
    *   are.
    */
  def ahead[S](
      slot: BigInt,
      slotMillis: BigInt,
      parent: DijkstraParent[S],
      clock: PosixClock,
      certifying: LeiosCertifying[F, S],
      tick: NewEpochState[Dijkstra] => Either[NodeError, NewEpochState[Dijkstra]],
      block: TxMeasure,
      eb: NewEpochState[Dijkstra] => F[EbMeasure],
      left: F[FiniteDuration],
      boundary: F[Option[Boundary]],
      changed: F[Boundary]
  )(using Raise[F, StorageError], Raise[F, Fatal]): F[Option[Result]] =
    def selected(
        ledger: NewEpochState[Dijkstra],
        certification: Certification,
        room: TxMeasure
    ): F[Option[Result]] =
      dijkstra(slot, parent, ledger, clock, certification, room, eb, left).map(Some(_))
    def ordinary(certification: Certification) = selected(parent.ticked, certification, block)
    DijkstraForge.decide(slot, slotMillis, parent, certifying).flatMap {
      case why @ (CertifyDecision.NothingAnnounced | _: CertifyDecision.TooEarly |
          _: CertifyDecision.NoCertificate) =>
        ordinary(Certification.Declined(why))
      case CertifyDecision.Certify(cert, point) =>
        // looked up once, before the slot's time applies, and applied as it was read
        // (`lookupClosure`, then `applyClosure` in the `timeout`, `:651-664`)
        certifying
          .closure(point)
          .flatMap(
            _.fold(Async[F].pure(Closure.NotHeld))(held =>
              inTime(
                certifying
                  .closed(parent.chain, parent.tip, parent.unticked, held, slot)
                  .flatMap(closed => Async[F].delay(closed.flatMap(tick))),
                boundary,
                changed
              )
            )
          )
          .flatMap {
            case Closure.Applied(after) =>
              selected(after, Certification.Certifying(cert, point), TxMeasure.zero)
            case Closure.NotHeld              => ordinary(Certification.NotHeld(point))
            case Closure.NotApplicable(cause) => ordinary(Certification.NotApplicable(point, cause))
            case Closure.Interrupted(Boundary.Replaced) => Async[F].pure(None)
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

  /** `application` of a held closure and the tick after it, one step that the slot's onset cuts
    * short, or that what it was prepared for was replaced (`timeout`, `NodeKernel/Forge.hs:656-664`
    * at ee9649b0): a boundary already reached leaves it no time. An application cut short is
    * cancelled and not waited for, since a blocking step ends only by itself; its fiber ends with a
    * value (FIB-2).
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
      eb: NewEpochState[Dijkstra] => F[EbMeasure],
      left: F[FiniteDuration]
  )(using Raise[F, StorageError]): F[Result] =
    for
      ebRoom <- eb(ledger)
      time <- left
      snapshot <- dijkstraSnapshots.forSlot(
        ledger,
        parent.tip.map(_.hash),
        slot,
        clock,
        SnapshotFor.Limits(block, ebRoom, time)
      )
    yield
      val split = BlockBuilder.partition(snapshot, block, ebRoom)
      val body = BlockBuilder.Assembly.dijkstra(
        split.ranking.transactions,
        certification.certificate,
        split.endorsing(slot, parent.protVer)
      )
      val count = split.ranking.chosen.size + split.endorsed.size
      (
        Selection(body, Some(certification)),
        Filled.Ahead(snapshot.partial, count, snapshot.withheld)
      )
