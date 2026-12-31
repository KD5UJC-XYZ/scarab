// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.network

import cats.effect.{Concurrent, Deferred, Temporal}
import fs2.concurrent.SignallingRef
import cats.effect.syntax.all.*
import cats.effect.std.Queue
import cats.syntax.all.*
import scala.collection.immutable.Queue as Fifo
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.protocol.Mux as WireMux
import xyz.kd5ujc.scarab.network.egress.EgressLane

/** Egress.hs:149–213 at ouroboros-network c45735a5: one SDU turn per active channel. Each lane
  * (mini-protocol and direction) has a soft byte budget like the reference's
  * `egressSoftBufferLimit` (network-mux `Network/Mux.hs`, `muxChannel`): `send` appends while fewer
  * than `limit` bytes are buffered on the lane, so one message may overshoot, and later senders
  * wait. Bytes are released as each SDU is written.
  */
private[network] object MuxEgress:
  final case class Lane(protocol: Int, role: Mux.Role)

  private enum Command[F[_]]:
    case Send(lane: Lane, bytes: Bytes)
    case Flush(ack: Deferred[F, Unit])

  private final case class Active(lane: Lane, head: Bytes, tail: Fifo[Bytes])
  final case class Part(lane: Lane, bytes: Bytes, last: Boolean)
  private final case class Schedule[F[_]](
      active: Vector[Active],
      fence: Option[Deferred[F, Unit]]
  ):
    def append(lane: Lane, bytes: Bytes): Schedule[F] =
      val index = active.indexWhere(_.lane == lane)
      if index < 0 then copy(active = active :+ Active(lane, bytes, Fifo.empty))
      else
        val current = active(index)
        copy(active = active.updated(index, current.copy(tail = current.tail.enqueue(bytes))))

    def next(limit: Int): Option[(Part, Schedule[F])] = active.headOption.map { current =>
      val remaining = current.head.drop(limit)
      val next =
        if remaining.nonEmpty then Some(current.copy(head = remaining))
        else current.tail.dequeueOption.map { (head, tail) => Active(current.lane, head, tail) }
      Part(current.lane, current.head.take(limit), remaining.isEmpty) ->
        copy(active = active.drop(1) ++ next.toVector)
    }

    /** The W49 Wanton is one byte stream per protocol and direction. A queued message boundary does
      * not end an SDU if more bytes from that channel fit in this turn.
      */
    def nextBuffered(limit: Int): Option[(Part, Schedule[F])] = active.headOption.map { current =>
      val first = current.head.take(limit)
      val leftover = current.head.drop(limit)
      val (part, nextActive) =
        if leftover.nonEmpty then first -> Some(current.copy(head = leftover))
        else
          @scala.annotation.tailrec
          def consume(
              chunks: Vector[Bytes],
              size: Int,
              tail: Fifo[Bytes]
          ): (Bytes, Option[Active]) =
            def joined: Bytes =
              if chunks.sizeIs == 1 then first
              else
                val result = new Array[Byte](size)
                chunks.foldLeft(0) { (offset, chunk) =>
                  chunk.copyTo(result, offset)
                  offset + chunk.size
                }
                Bytes.wrap(result)
            tail.dequeueOption match
              case None => joined -> None
              case Some((head, rest)) if size == limit =>
                joined -> Some(Active(current.lane, head, rest))
              case Some((head, rest)) =>
                val taken = head.take(limit - size)
                val remaining = head.drop(taken.size)
                val updated = if remaining.nonEmpty then remaining +: rest else rest
                consume(chunks :+ taken, size + taken.size, updated)
          consume(Vector(first), first.size, current.tail)
      Part(current.lane, part, nextActive.isEmpty) ->
        copy(active = active.drop(1) ++ nextActive.toVector)
    }

  /** A sender waiting for its lane to drain below the limit. The granting writer queues `command`
    * itself, in grant order, and then completes `admitted`.
    */
  private final case class Waiter[F[_]](
      command: Command[F],
      size: Long,
      admitted: Deferred[F, Unit]
  )

  private final case class Budget[F[_]](held: Long, writing: Long, waiters: Fifo[Waiter[F]])

  trait Output[F[_]]:
    def send[A](
        protocol: Int,
        role: Mux.Role,
        bytes: Bytes,
        abandon: F[A],
        receipt: Option[Deferred[F, Unit]] = None
    ): F[Either[A, Unit]]
    def flush: F[Unit]

    /** Completes once everything sent on the lane has been written. */
    def drain(lane: Lane): F[Unit]

    /** Completes once the writer has taken everything sent on the lane, the last of it perhaps in a
      * batch it is still writing.
      */
    def taken(lane: Lane): F[Unit]

  final class Outbox[F[_]] private[MuxEgress] (
      inbox: Queue[F, Command[F]],
      budgets: SignallingRef[F, Map[Lane, Budget[F]]],
      limit: Long,
      payloadLimit: Int
  )(using F: Concurrent[F])
      extends Output[F]:
    private def empty: Budget[F] = Budget(0L, 0L, Fifo.empty)

    /** Admit `bytes` on the lane now, or park a waiter until the lane has room or `abandon`
      * completes. `Right` once the message is queued, `Left` with what `abandon` gave when it never
      * will be.
      *
      * Admission and queueing are one atomic step against release, so a message is never queued
      * without its bytes counted; and a waiter that gives up is withdrawn in one atomic step
      * against release too, so the result says what became of the message whichever of the two
      * comes first. A message admitted at once is queued whatever `abandon` does (issue 389: a send
      * raced the connection's closure against its own admission, and reported the closure for a
      * message that was queued, written and read by the peer). A cancelled waiter owns nothing: it
      * is withdrawn while parked, and once granted its message is already queued (cancellation
      * after submission leaves work queued) and the writer releases its bytes.
      */
    def send[A](
        protocol: Int,
        role: Mux.Role,
        bytes: Bytes,
        abandon: F[A],
        receipt: Option[Deferred[F, Unit]]
    ): F[Either[A, Unit]] =
      val lane = Lane(protocol, role)
      val command: Command[F] = Command.Send(lane, bytes)
      F.uncancelable { poll =>
        receipt.fold(Deferred[F, Unit])(F.pure).flatMap { admitted =>
          val waiter = Waiter[F](command, bytes.size.toLong, admitted)
          // true while the waiter was still parked, false once release has granted it
          val withdraw: F[Boolean] = budgets.modify { all =>
            all.get(lane).filter(_.waiters.exists(_.admitted eq admitted)).fold(all -> false) {
              budget =>
                all.updated(
                  lane,
                  budget.copy(waiters = budget.waiters.filterNot(_.admitted eq admitted))
                ) -> true
            }
          }
          budgets
            .modify { all =>
              val budget = all.getOrElse(lane, empty)
              if budget.waiters.isEmpty && budget.held < limit then
                (all.updated(lane, budget.copy(held = budget.held + waiter.size)), true)
              else (all.updated(lane, budget.copy(waiters = budget.waiters.enqueue(waiter))), false)
            }
            .flatMap {
              case true => (inbox.offer(command) *> receipt.traverse_(_.complete(()))).as(Right(()))
              case false =>
                poll(F.race(abandon, admitted.get))
                  .onCancel(withdraw.ifM(F.unit, admitted.get))
                  .flatMap {
                    case Right(_) => F.pure(().asRight[A])
                    // a granted waiter's message is queued by release before `admitted` completes
                    case Left(reason) =>
                      withdraw.ifM(
                        ifTrue = F.pure(reason.asLeft[Unit]),
                        ifFalse = admitted.get.as(().asRight[A])
                      )
                  }
            }
        }
      }

    /** The bytes of one written SDU leave the lane's buffer; waiters that now fit are admitted in
      * arrival order.
      */
    private def release(lane: Lane, written: Int, intoBatch: Boolean = false): F[Unit] =
      F.uncancelable { _ =>
        budgets
          .modify { all =>
            val budget = all.getOrElse(lane, empty)
            @scala.annotation.tailrec
            def grant(
                held: Long,
                waiters: Fifo[Waiter[F]],
                granted: Vector[Waiter[F]]
            ): (Long, Fifo[Waiter[F]], Vector[Waiter[F]]) =
              waiters.dequeueOption match
                case Some((head, rest)) if held < limit =>
                  grant(held + head.size, rest, granted :+ head)
                case _ => (held, waiters, granted)
            val (held, waiters, granted) =
              grant(budget.held - written, budget.waiters, Vector.empty)
            val writing = if intoBatch then budget.writing + written else budget.writing
            val updated =
              if held == 0L && writing == 0L && waiters.isEmpty then all - lane
              else all.updated(lane, Budget(held, writing, waiters))
            (updated, granted)
          }
          .flatMap(_.traverse_(w => inbox.offer(w.command) *> w.admitted.complete(()).void))
      }

    // A successful physical write releases the bytes held by this batch, grouped by protocol
    // and direction. A failed write retains the holds until the connection closes.
    private def complete(parts: Vector[Part]): F[Unit] =
      val counts = parts.groupMapReduce(_.lane)(_.bytes.size.toLong)(_ + _)
      budgets.update { all =>
        counts.foldLeft(all) { case (rest, (lane, count)) =>
          rest.updatedWith(lane)(_.flatMap { b =>
            val writing = b.writing - count
            Option
              .unless(b.held == 0L && writing == 0L && b.waiters.isEmpty)(b.copy(writing = writing))
          })
        }
      }

    def drain(lane: Lane): F[Unit] = budgets.waitUntil(!_.contains(lane))

    def taken(lane: Lane): F[Unit] =
      budgets.waitUntil(_.get(lane).forall(b => b.held == 0L && b.waiters.isEmpty))

    // A flush is not byte-counted: it carries no payload and must reach the writer even while every
    // lane is full.
    def flush: F[Unit] = Deferred[F, Unit].flatMap { ack =>
      inbox.offer(Command.Flush(ack)) *> ack.get
    }

    // Stop importing at a global fence. Later commands cannot extend its predecessor set;
    // round-robin service drains that finite prefix before acknowledging it.
    private def fill(initial: Schedule[F]): F[Schedule[F]] = F.tailRecM(initial) { state =>
      def accept(command: Command[F]): Either[Schedule[F], Schedule[F]] = command match
        case Command.Send(lane, bytes) => Left(state.append(lane, bytes))
        case Command.Flush(ack)        => Right(state.copy(fence = Some(ack)))
      if state.fence.nonEmpty then F.pure(Right(state))
      else
        inbox.tryTake.flatMap {
          case Some(command)                 => F.pure(accept(command))
          case None if state.active.nonEmpty => F.pure(Right(state))
          case None                          => inbox.take.map(accept)
        }
    }

    // Import the finite prefix already admitted when this SDU turn begins. A fence leaves all
    // later commands in the inbox. New arrivals cannot postpone a turn indefinitely.
    private def admitted(initial: Schedule[F]): F[Schedule[F]] =
      if initial.fence.nonEmpty then F.pure(initial)
      else
        inbox.size.flatMap { size =>
          F.tailRecM((initial, size)) { (state, left) =>
            if left == 0 then F.pure(Right(state))
            else
              inbox.tryTake.map {
                case Some(Command.Send(lane, bytes)) => Left((state.append(lane, bytes), left - 1))
                case Some(Command.Flush(ack))        => Right(state.copy(fence = Some(ack)))
                case None                            => Right(state)
              }
          }
        }

    def run(write: (Lane, Bytes) => F[Either[NetworkError, Unit]]): F[NetworkError] =
      F.tailRecM(Schedule[F](Vector.empty, None)) { state =>
        fill(state).flatMap { ready =>
          ready.next(payloadLimit) match
            case Some((part, next)) =>
              write(part.lane, part.bytes).flatMap {
                case Left(reason) => F.pure(Right(reason))
                case Right(_)     => release(part.lane, part.bytes.size).as(Left(next))
              }
            case None =>
              ready.fence.traverse_(_.complete(())) *>
                F.pure(Left(Schedule[F](Vector.empty, None)))
        }
      }

    /** W49's withBatch (ouroboros-network 7732e7ec, Network/Mux/Egress.hs:249–337) rotates one SDU
      * at a time within a lane. The byte threshold includes headers and is tested after adding an
      * SDU. A full batch never waits for more work.
      */
    def runBatches(
        batchBytes: Int,
        pollInterval: FiniteDuration = Duration.Zero
    )(write: Vector[Part] => F[Either[NetworkError, Unit]])(using
        timer: Temporal[F]
    ): F[NetworkError] =
      val empty = Schedule[F](Vector.empty, None)
      def build(
          ready: Schedule[F],
          parts: Vector[Part],
          bytes: Long
      ): F[(Vector[Part], Schedule[F])] =
        ready.nextBuffered(payloadLimit) match
          case None => F.pure(parts -> ready)
          case Some((part, next)) =>
            val updated = parts :+ part
            val count = bytes + WireMux.HeaderBytes + part.bytes.size
            // takeIntoBatch removes the bytes from the Wanton while the writer holds the batch.
            // Its flush fence runs on this writer only after the physical write succeeds.
            release(part.lane, part.bytes.size, intoBatch = true) *> (
              if updated.sizeIs >= 100 || count >= batchBytes || next.fence.nonEmpty && next.active.isEmpty
              then F.pure(updated -> next)
              else admitted(next).flatMap(build(_, updated, count))
            )
      def oneBatch(
          state: Schedule[F],
          started: FiniteDuration
      ): F[Either[Schedule[F], NetworkError]] =
        fill(state).flatMap(ready => build(ready, Vector.empty, 0L)).flatMap {
          case (batch, next) if batch.nonEmpty =>
            F.uncancelable { poll =>
              poll(write(batch)).flatTap {
                case Right(_) => complete(batch)
                case Left(_)  => F.unit
              }
            }.flatMap {
              case Left(reason) => F.pure(Right(reason))
              case Right(_) =>
                val pause =
                  if pollInterval > Duration.Zero && next.active.isEmpty && next.fence.isEmpty then
                    inbox.size.flatMap { queued =>
                      if queued > 0 then F.unit
                      else
                        timer.monotonic.flatMap { end =>
                          val remaining = pollInterval - (end - started)
                          timer.sleep(remaining).whenA(remaining > Duration.Zero)
                        }
                    }
                  else F.unit
                pause.as(Left(next))
            }
          case (_, next) => next.fence.traverse_(_.complete(())).as(Left(empty))
        }
      F.tailRecM(empty) { state =>
        if pollInterval > Duration.Zero then timer.monotonic.flatMap(oneBatch(state, _))
        else oneBatch(state, Duration.Zero)
      }

  /** A limit that is not positive is refused with an `IllegalArgumentException`: a kept site of
    * ERR-4 (#1035), since `Mux` checks the configured payload size as a typed `MuxSetup` error but
    * not this budget, and `MuxEgressSuite` pins the exception.
    *
    * @param limit
    *   The soft byte budget of each lane, positive.
    */
  @SuppressWarnings(Array("xyz.kd5ujc.scarab.warts.SystemTimeAndUnsafeRun"))
  def create[F[_]: Concurrent](limit: Long, payloadLimit: Int): F[Outbox[F]] =
    if limit <= 0 then
      Concurrent[F].raiseError(
        new IllegalArgumentException(s"egress buffer limit must be positive: $limit")
      )
    else
      (Queue.unbounded[F, Command[F]], SignallingRef.of[F, Map[Lane, Budget[F]]](Map.empty))
        .mapN(new Outbox(_, _, limit, payloadLimit))

  /** One writer per active lane, as in Network/Mux.hs. A bearer waiting for a scheduled grant must
    * leave its direct and reserved writers free to make progress.
    */
  final class Scheduled[F[_]] private[MuxEgress] (
      direct: Outbox[F],
      slice: Option[Outbox[F]],
      scheduled: Outbox[F],
      laneOf: (Int, Mux.Role) => EgressLane
  )(using F: Temporal[F])
      extends Output[F]:
    private def queue(lane: EgressLane): Outbox[F] = lane match
      case EgressLane.Direct    => direct
      case EgressLane.Slice     => slice.getOrElse(scheduled)
      case EgressLane.Scheduled => scheduled

    def send[A](
        protocol: Int,
        role: Mux.Role,
        bytes: Bytes,
        abandon: F[A],
        receipt: Option[Deferred[F, Unit]]
    ): F[Either[A, Unit]] =
      queue(laneOf(protocol, role)).send(protocol, role, bytes, abandon, receipt)

    def drain(lane: Lane): F[Unit] = queue(laneOf(lane.protocol, lane.role)).drain(lane)
    def taken(lane: Lane): F[Unit] = queue(laneOf(lane.protocol, lane.role)).taken(lane)

    def flush: F[Unit] =
      // Queue all fences before waiting for any one writer to clear its backlog.
      F.both(direct.flush, F.both(slice.traverse_(_.flush), scheduled.flush)).void

    def run(batchBytes: Int, pollInterval: FiniteDuration = Duration.Zero)(
        write: (EgressLane, Vector[Part]) => F[Either[NetworkError, Unit]]
    ): F[NetworkError] =
      def writer(lane: EgressLane, outbox: Outbox[F]) =
        outbox.runBatches(batchBytes, pollInterval)(write(lane, _))
      val ranked = writer(EgressLane.Scheduled, scheduled)
      val budgeted =
        slice.fold(ranked)(out => F.race(writer(EgressLane.Slice, out), ranked).map(_.merge))
      F.race(writer(EgressLane.Direct, direct), budgeted).map(_.merge)

  def scheduled[F[_]: Temporal](
      limit: Long,
      payloadLimit: Int,
      sliceEnabled: Boolean,
      laneOf: (Int, Mux.Role) => EgressLane
  ): F[Scheduled[F]] =
    val queue = create[F](limit, payloadLimit)
    (queue, Option.when(sliceEnabled)(queue).sequence, queue).mapN(new Scheduled(_, _, _, laneOf))
