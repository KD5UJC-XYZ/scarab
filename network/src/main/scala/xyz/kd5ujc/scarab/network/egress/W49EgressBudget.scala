// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.network.egress

import cats.effect.{Deferred, Ref, Resource, Temporal}
import cats.effect.std.Mutex
import cats.effect.syntax.all.*
import cats.syntax.all.*
import scala.collection.immutable.SortedSet
import scala.concurrent.duration.*

/** One outbound budget shared by its registered bearers. Each transition that reads a rank and
  * charges its sink runs under the same mutex as the bucket transition (network b658ab88,
  * Network/Mux/Egress/Bucket.hs, awaitGrantWith). No waiter holds the mutex while it sleeps.
  */
final class W49EgressBudget[F[_]] private (
    config: W49EgressBudget.Config,
    lock: Mutex[F],
    ref: Ref[F, W49EgressBudget.State[F]]
)(using F: Temporal[F]):
  import W49EgressBudget.*

  /** A pool reindex and a grant's rank/read/charge transition are separate STM transactions in W49
    * (PoolAllowances.hs:144-174,286-355 at ouroboros-network 7732e7ec).
    */
  private[egress] def updatePoolIndex[A](change: F[A]): F[A] = lock.lock.surround(change)

  def register(
      rankAt: FiniteDuration => F[Int],
      charge: (FiniteDuration, Int, Map[Int, Int]) => F[Unit],
      onGrant: GrantEvent => F[Unit] = (_: GrantEvent) => F.unit
  ): Resource[F, EgressGrants[F]] =
    registerRanked(
      now => rankAt(now).map(t => Ranked(t, batch => charge(now, t, batch))),
      onGrant
    )

  private[egress] def registerRanked(
      select: FiniteDuration => F[Ranked[F]],
      onGrant: GrantEvent => F[Unit]
  ): Resource[F, EgressGrants[F]] =
    Resource
      .eval(
        (
          lock.lock.surround(
            ref.modify(s => (s.copy(nextBearer = s.nextBearer + 1), s.nextBearer))
          ),
          // the tier the bearer's last batch was granted at, where that batch's write counts
          Ref.of[F, Option[Int]](None)
        ).tupled
      )
      .map { (bearer, granted) =>
        new EgressGrants[F]:
          def beforeWrite(
              lane: EgressLane,
              wireBytes: Int,
              bytesByProtocol: Map[Int, Int],
              waitWritable: FiniteDuration,
              previousWrite: FiniteDuration
          ): F[Unit] = lane match
            case EgressLane.Direct => F.unit
            case other =>
              val slice = other == EgressLane.Slice && config.sliceShare > 0
              granted.get.flatMap { tier =>
                acquire(
                  Request(
                    bearer,
                    slice,
                    wireBytes,
                    bytesByProtocol,
                    waitWritable,
                    tier.map(Wrote(_, previousWrite))
                  ),
                  select,
                  event => granted.set(Some(event.tier)).unlessA(slice) *> onGrant(event)
                )
              }

          def afterWrite(lane: EgressLane, wireBytes: Int, completed: FiniteDuration): F[Unit] =
            lane match
              case EgressLane.Direct =>
                lock.lock.surround(
                  ref.update(s =>
                    s.copy(budget = s.budget.charged(EgressBucket.picos(completed), wireBytes))
                  )
                )
              case _ => F.unit
      }

  def setRate(rateBytesPerSecond: Double): F[Unit] = lock.lock.surround(F.uncancelable { _ =>
    (F.monotonic, ref.get).tupled.flatMap { (now, s) =>
      val t = EgressBucket.picos(now)
      publish(
        s,
        s.copy(
          budget = s.budget.atRate(t, rateBytesPerSecond),
          floor = s.floor.atRate(t, rateBytesPerSecond * config.floorShare)
        ),
        rateSet = true
      )
    }
  })

  def takeBursts(drain: Boolean): F[Vector[EgressBurst.Burst]] = lock.lock.surround {
    F.monotonic.flatMap(now =>
      ref.modify { s =>
        val (bursts, next) = s.bursts.take(now, s.gap, drain)
        (s.copy(bursts = next), bursts)
      }
    )
  }

  /** Read diagnostics in one coherent snapshot without draining the burst detector. */
  def snapshot: F[Snapshot] = (F.monotonic, ref.get).mapN { (now, s) =>
    Snapshot(
      s.budget.tokenLevel(EgressBucket.picos(now)),
      s.waiters.order.size,
      s.borrowers.order.size,
      s.floorQueue.valuesIterator.map(_.size).sum,
      s.sources,
      s.served.filter((_, v) => now - v.last <= ServedWindow)
    )
  }

  /** Wake the new budget head, floor pick, and the borrower of a budget that is idle or changed its
    * rate, only. Other ranked peers retain their own refresh timers, independent of traffic on the
    * other bearers.
    */
  private def publish(old: State[F], next: State[F], rateSet: Boolean = false): F[Unit] =
    if next.sleepers.isEmpty then ref.set(next)
    else
      def changed(prior: Option[Long], current: Option[Long], force: Boolean): Option[Long] =
        current.filter(_ => force || prior != current)
      val idle = old.waiters.order.nonEmpty && next.waiters.order.isEmpty
      // the borrower reckons with the budget's rate, and asks again at another only (`bRateSet`)
      val rateChanged = old.budget.rate != next.budget.rate
      val heads = List(
        changed(old.waiters.head, next.waiters.head, rateSet),
        changed(old.borrowers.head, next.borrowers.head, idle || rateChanged),
        changed(old.floorPick, next.floorPick, rateSet)
      ).flatten.distinct
      ref.set(next) *> heads.traverse_(ticket =>
        next.sleepers.get(ticket).traverse_(_.complete(()).void)
      )

  private def acquire(
      req: Request,
      select: FiniteDuration => F[Ranked[F]],
      onGrant: GrantEvent => F[Unit]
  ): F[Unit] =
    F.uncancelable { poll =>
      F.monotonic.flatMap { asked =>
        def selection(now: FiniteDuration): F[Ranked[F]] =
          if req.isSlice then F.pure(Ranked(255, _ => F.unit)) else select(now)
        def finish(
            old: State[F],
            next: State[F],
            now: FiniteDuration,
            ranked: Ranked[F],
            source: Source
        ): F[Unit] =
          val tier = ranked.tier
          ranked.charge(req.byProtocol) *> publish(
            old,
            next.record(req, tier, source, now, asked)
          ) *> onGrant(
            GrantEvent(now, req.bearer, tier, req.bytes, source)
          )
        def enqueue(now: FiniteDuration, st: State[F], tier: Int): F[Long] =
          val ticket = st.nextTicket
          val rank =
            if req.isSlice then EgressBucket.queueRank(None, req.bearer, tier, now)
            else EgressBucket.queueRank(config.rotation, req.bearer, tier, now)
          publish(
            st,
            st.copy(nextTicket = ticket + 1)
              .joined(req.isSlice, ticket, rank, config.floorShare > 0, now)
          ).as(ticket)
        def cleanup(ticket: Long): F[Unit] = lock.lock.surround {
          (ref.get, F.monotonic).tupled.flatMap { (st, now) =>
            if st.queue(req.isSlice).keys.contains(ticket) then
              publish(st, st.left(req.isSlice, ticket, now))
            else F.unit
          }
        }
        def attempt(
            ticket: Long,
            refresh: FiniteDuration
        ): F[Option[(Deferred[F, Unit], FiniteDuration, FiniteDuration)]] = lock.lock.surround {
          (ref.get, F.monotonic).tupled.flatMap { (current, now) =>
            val due = now >= refresh
            val nextRefresh = if due then now + Refresh else refresh
            val queued = current.queue(req.isSlice)
            val oldRank = queued.keys(ticket)
            val oldTier = (oldRank >>> 24).toInt
            val tierCheck =
              due || queued.head.contains(ticket) || current.floorPick.contains(ticket)
            val t = EgressBucket.picos(now)
            def park(
                st: State[F],
                wake: Option[BigInt]
            ): F[Option[(Deferred[F, Unit], FiniteDuration, FiniteDuration)]] =
              Deferred[F, Unit].flatMap { signal =>
                val parked = st.copy(sleepers = st.sleepers.updated(ticket, signal))
                val delay = wake.fold(nextRefresh - now)(at =>
                  EgressBucket.waitFor(t, at).min(nextRefresh - now)
                )
                publish(current, parked).as(Some((signal, delay, nextRefresh)))
              }
            if !tierCheck then park(current, None)
            else
              selection(now).flatMap { ranked =>
                val tier = ranked.tier
                val rank =
                  if !due && oldTier == tier then oldRank
                  else
                    EgressBucket.queueRank(
                      if req.isSlice then None else config.rotation,
                      req.bearer,
                      tier,
                      now
                    )
                val moved = oldRank != rank
                val st = if moved then
                  val updated = current
                    .left(req.isSlice, ticket, now)
                    .joined(req.isSlice, ticket, rank, config.floorShare > 0, now)
                  if (tier < 4) == (oldTier < 4) then updated.copy(bursts = current.bursts)
                  else updated
                else current
                val head = st.queue(req.isSlice).head.contains(ticket)
                val primary = if head then st.takePrimary(req, t) else Left(None)
                val result = primary match
                  case ok @ Right(_) => ok
                  case Left(wake) if !req.isSlice && st.floorPick.contains(ticket) =>
                    st.floor.grantAt(t, req.bytes) match
                      case EgressBucket.Grant.Ready(full) =>
                        val next =
                          EgressFloor.forTier(tier).fold(st.round)(st.round.granted(_, req.bytes))
                        Right(
                          (
                            st.copy(
                              floor = st.floor.copy(full = full),
                              budget = st.budget.charged(t, req.bytes),
                              round = next
                            ),
                            Source.Floor
                          )
                        )
                      case EgressBucket.Grant.NotReady(at) => Left(Some(wake.fold(at)(_.min(at))))
                  case wait => wait
                result match
                  case Right((next, src)) =>
                    // The reference records the grant while the bearer is still counted in the queue.
                    val acted =
                      next.record(req, tier, src, now, asked).left(req.isSlice, ticket, now)
                    ranked.charge(req.byProtocol) *> publish(
                      current,
                      acted
                    ) *> onGrant(GrantEvent(now, req.bearer, tier, req.bytes, src)).as(None)
                  case Left(wake) =>
                    park(st, wake)
              }
          }
        }
        def wait(ticket: Long): F[Unit] = F.tailRecM(asked + Refresh) { refresh =>
          F.uncancelable(_ => attempt(ticket, refresh)).flatMap {
            case None                         => F.pure(Right(()))
            case Some((changed, delay, next)) => F.race(changed.get, F.sleep(delay)).as(Left(next))
          }
        }
        val start: F[Option[Long]] = lock.lock.surround {
          (ref.get, F.monotonic).tupled.flatMap { (s, now) =>
            selection(now).flatMap { ranked =>
              val tier = ranked.tier
              if s.queue(req.isSlice).order.isEmpty then
                s.takePrimary(req, EgressBucket.picos(now)) match
                  case Right((next, src)) => finish(s, next, now, ranked, src).as(None)
                  case Left(_)            => enqueue(now, s, tier).map(Some(_))
              else enqueue(now, s, tier).map(Some(_))
            }
          }
        }
        start.flatMap(_.traverse_(ticket => poll(wait(ticket)).guarantee(cleanup(ticket))))
      }
    }

object W49EgressBudget:
  final case class Config(
      rateBytesPerSecond: Double,
      capacity: Int,
      rotation: Option[EgressBucket.Rotation],
      floorShare: Double,
      sliceShare: Double
  )
  enum Source:
    case Bucket, Borrow, Floor

  /** A rank and its debit share the allowance observation made inside one grant attempt. */
  private[egress] final case class Ranked[F[_]](tier: Int, charge: Map[Int, Int] => F[Unit])

  final case class GrantEvent(
      at: FiniteDuration,
      bearer: Long,
      tier: Int,
      bytes: Int,
      source: Source
  )
  final case class Served(last: FiniteDuration, waited: Double, own: Double)
  final case class Snapshot(
      tokens: Double,
      scheduledWaiters: Int,
      sliceWaiters: Int,
      floorWaiters: Int,
      grants: Map[Source, Long],
      served: Map[(Int, Long), Served]
  )
  private val Refresh = 7.seconds
  private val ServedWindow = 59.seconds
  private final case class Request(
      bearer: Long,
      isSlice: Boolean,
      bytes: Int,
      byProtocol: Map[Int, Int],
      writable: FiniteDuration,
      previous: Option[Wrote]
  )

  /** The tier a bearer's previous batch was granted at, and how long it took to write (`Wrote`,
    * `network-mux/src/Network/Mux/Egress/Bucket.hs:722-725` at ouroboros-network b658ab88).
    */
  private final case class Wrote(tier: Int, took: FiniteDuration)
  private final case class WaitKey(rank: Long, ticket: Long)
  private given Ordering[WaitKey] = Ordering.fromLessThan { (a, b) =>
    a.rank < b.rank || (a.rank == b.rank && java.lang.Long.compareUnsigned(a.ticket, b.ticket) < 0)
  }
  private val ticketOrder: Ordering[Long] = java.lang.Long.compareUnsigned(_, _)
  private final case class Queue(order: SortedSet[WaitKey], keys: Map[Long, Long]):
    def head: Option[Long] = order.headOption.map(_.ticket)
    def joined(ticket: Long, rank: Long): Queue =
      Queue(order + WaitKey(rank, ticket), keys.updated(ticket, rank))
    def left(ticket: Long): Queue =
      keys.get(ticket).fold(this)(r => Queue(order - WaitKey(r, ticket), keys - ticket))
  private val emptyQueue = Queue(SortedSet.empty, Map.empty)
  private final case class State[F[_]](
      budget: EgressBucket.State,
      slice: EgressBucket.State,
      floor: EgressBucket.State,
      round: EgressFloor.State,
      waiters: Queue,
      borrowers: Queue,
      floorQueue: Map[EgressFloor.Class, SortedSet[Long]],
      nextBearer: Long,
      nextTicket: Long,
      sleepers: Map[Long, Deferred[F, Unit]],
      bursts: EgressBurst.Detector,
      sources: Map[Source, Long],
      served: Map[(Int, Long), Served],
      pruned: FiniteDuration
  ):
    def gap: FiniteDuration = EgressBurst.gapFor(budget.rate, budget.capacity)
    def queue(isSlice: Boolean): Queue = if isSlice then borrowers else waiters
    def floorPick: Option[Long] =
      round.pick(floorQueue.flatMap((cl, q) => q.headOption.map(cl -> _))).map(_._2)
    def joined(
        isSlice: Boolean,
        ticket: Long,
        rank: Long,
        withFloor: Boolean,
        now: FiniteDuration
    ): State[F] =
      if isSlice then copy(borrowers = borrowers.joined(ticket, rank))
      else
        val tier = (rank >>> 24).toInt
        val fl = EgressFloor.forTier(tier).filter(_ => withFloor)
        val fq = fl.fold(floorQueue)(cl =>
          floorQueue.updated(
            cl,
            floorQueue.getOrElse(cl, SortedSet.empty[Long](using ticketOrder)) + ticket
          )
        )
        val detected = if tier < 4 then bursts.queueChanged(now, gap, bursts.queued + 1) else bursts
        copy(waiters = waiters.joined(ticket, rank), floorQueue = fq, bursts = detected)
    def left(isSlice: Boolean, ticket: Long, now: FiniteDuration): State[F] =
      if isSlice then copy(borrowers = borrowers.left(ticket), sleepers = sleepers - ticket)
      else
        val tier = waiters.keys.get(ticket).map(r => (r >>> 24).toInt)
        val fq = tier
          .flatMap(EgressFloor.forTier)
          .fold(floorQueue)(cl => floorQueue.updatedWith(cl)(_.map(_ - ticket).filter(_.nonEmpty)))
        val detected =
          if tier.exists(_ < 4) then bursts.queueChanged(now, gap, bursts.queued - 1) else bursts
        copy(
          waiters = waiters.left(ticket),
          floorQueue = fq,
          bursts = detected,
          sleepers = sleepers - ticket
        )

    def takePrimary(req: Request, t: BigInt): Either[Option[BigInt], (State[F], Source)] =
      val own = if req.isSlice then slice else budget
      own.grantAt(t, req.bytes) match
        case EgressBucket.Grant.Ready(full) if req.isSlice =>
          Right(
            (
              copy(slice = slice.copy(full = full), budget = budget.charged(t, req.bytes)),
              Source.Bucket
            )
          )
        case EgressBucket.Grant.Ready(full) =>
          Right((copy(budget = budget.copy(full = full)), Source.Bucket))
        case EgressBucket.Grant.NotReady(at) if req.isSlice && waiters.order.isEmpty =>
          budget.grantAt(t, req.bytes) match
            case EgressBucket.Grant.Ready(full) =>
              Right((copy(budget = budget.copy(full = full)), Source.Borrow))
            case EgressBucket.Grant.NotReady(later) => Left(Some(at.min(later)))
        case EgressBucket.Grant.NotReady(at) => Left(Some(at))

    def record(
        req: Request,
        tier: Int,
        src: Source,
        now: FiniteDuration,
        asked: FiniteDuration
    ): State[F] =
      val counts = sources.updated(src, sources.getOrElse(src, 0L) + 1)
      if req.isSlice then copy(sources = counts)
      else
        val waited = now - asked
        val detector = bursts.grant(now, gap, tier, req.bearer, req.bytes, waited, req.writable)
        val prune = now - pruned >= ServedWindow
        val kept = if prune then served.filter((_, v) => now - v.last <= ServedWindow) else served
        val key = (tier, req.bearer)
        // the write counts at its own batch's tier, as of the bearer's last grant there: it is no
        // grant itself (`served`, `Bucket.hs:866-877` at b658ab88)
        val written = req.previous.fold(kept)(w =>
          kept.updatedWith((w.tier, req.bearer))(
            _.map(s => s.copy(own = s.own + w.took.toNanos / 1e9))
          )
        )
        val prev = written.get(key)
        def decay(f: Served => Double): Double = prev.fold(0d)(v =>
          f(v) * math.exp(
            -(now - v.last).max(Duration.Zero).toNanos.toDouble / ServedWindow.toNanos
          )
        )
        val v = Served(
          now,
          decay(_.waited) + waited.toNanos / 1e9,
          decay(_.own) + req.writable.toNanos / 1e9
        )
        copy(
          bursts = detector,
          sources = counts,
          served = written.updated(key, v),
          pruned = if prune then now else pruned
        )

  def create[F[_]: Temporal](config: Config): F[W49EgressBudget[F]] =
    (Temporal[F].monotonic, Mutex[F]).tupled.flatMap { (now, lock) =>
      val budget =
        EgressBucket.State(config.rateBytesPerSecond, config.capacity, EgressBucket.picos(now))
      val s = State[F](
        budget,
        budget.copy(rate = budget.rate * config.sliceShare),
        budget.copy(rate = budget.rate * config.floorShare),
        EgressFloor.empty(config.capacity),
        emptyQueue,
        emptyQueue,
        Map.empty,
        0L,
        0L,
        Map.empty,
        EgressBurst.empty,
        Map.empty,
        Map.empty,
        now
      )
      Ref.of[F, State[F]](s).map(new W49EgressBudget(config, lock, _))
    }
