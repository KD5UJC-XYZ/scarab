// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.data.{NonEmptyVector, OptionT}
import cats.effect.{Async, Ref, Resource}
import cats.effect.implicits.*
import cats.effect.std.Mutex
import cats.syntax.all.*
import com.comcast.ip4s.IpAddress
import fs2.concurrent.SignallingRef
import scala.collection.immutable.SortedSet
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.ledger.LedgerRelay
import xyz.kd5ujc.scarab.network.{NodeAddresses, SocketFamily}
import xyz.kd5ujc.scarab.network.egress.W49PoolAllowances
import xyz.kd5ujc.scarab.network.selection.{DiffusionMode, LedgerPeersCache, UseLedgerPeers}

/** ouroboros-network b658ab88, Diffusion/PoolRelays.hs:137-640. This index is independent of the
  * governor's random relay sample. Two DNS workers populate every big pool's bounded relay list,
  * and publish each address answer while the remaining lookups are in flight.
  */
private[node] object W49PoolRelays:
  final case class Worker[F[_]](
      allowances: W49PoolAllowances[F, IpAddress, LedgerRelay],
      local: NodeAddresses,
      setting: SignallingRef[F, UseLedgerPeers]
  )

  /** Pool relay discovery requires responder mode and a budget (ouroboros-network 7732e7ec,
    * Diffusion.hs:689-704).
    */
  def configure[F[_]: Async](
      allowances: Option[W49PoolAllowances[F, IpAddress, LedgerRelay]],
      mode: DiffusionMode,
      listening: Option[NodeAddresses],
      initial: UseLedgerPeers
  ): F[Option[Worker[F]]] =
    (allowances, listening.filter(_ => mode == DiffusionMode.InitiatorAndResponder)).tupled
      .traverse { (meter, local) =>
        SignallingRef[F, UseLedgerPeers](initial).map(Worker(meter, local, _))
      }

  private type Pools = Vector[NonEmptyVector[LedgerRelay]]
  private type Targets = Map[DnsName, Vector[DnsName]]
  private type Addrs = Map[(DnsName, SocketFamily), Vector[IpAddress]]
  private type Entries = Vector[Vector[Either[IpAddress, DnsName]]]
  private val relayLimit = 16
  private val addressLimit = 8
  private val indexLimit = 8192

  private def service(name: String): DnsName = DnsName.fullyQualified(s"_cardano._tcp.$name")

  private def entries(pools: Pools, targets: Targets): Entries =
    pools.map(
      _.toVector
        .take(relayLimit)
        .flatMap {
          case LedgerRelay.Address(ip, _)  => IpAddress.fromBytes(ip.octets.toArray).map(Left(_))
          case LedgerRelay.Domain(name, _) => Vector(Right(DnsName.fullyQualified(name)))
          case LedgerRelay.Srv(name) => targets.getOrElse(service(name), Vector.empty).map(Right(_))
        }
        .take(relayLimit)
    )

  /* The address's ordinal within its pool precedes stake position in the rank. This fills the
   * index in rounds, and each selected address keeps all pool positions that route to it.
   */
  private[node] final case class Routes(
      byAddress: Map[IpAddress, SortedSet[(Int, Int)]],
      ranked: SortedSet[((Int, Int), IpAddress)]
  ):
    private def update(ip: IpAddress, f: SortedSet[(Int, Int)] => SortedSet[(Int, Int)]): Routes =
      val old = byAddress.getOrElse(ip, SortedSet.empty[(Int, Int)])
      val next = f(old)
      val without = old.headOption.fold(ranked)(r => ranked - (r -> ip))
      Routes(
        if next.isEmpty then byAddress.removed(ip) else byAddress.updated(ip, next),
        next.headOption.fold(without)(r => without + (r -> ip))
      )

    def added(rs: Vector[(IpAddress, (Int, Int))]): Routes =
      rs.foldLeft(this)((acc, pair) => acc.update(pair._1, _ + pair._2))

    def removed(rs: Vector[(IpAddress, (Int, Int))]): Routes =
      rs.foldLeft(this)((acc, pair) => acc.update(pair._1, _ - pair._2))

    private def positions(ip: IpAddress): Vector[Int] =
      byAddress.get(ip).iterator.flatMap(_.iterator.map(_._2)).toSet.toVector.sorted

    def index(limit: Int): Map[IpAddress, Vector[Int]] =
      ranked.iterator.take(limit).map((_, ip) => ip -> positions(ip)).toMap

    def changes(
        before: Routes,
        touched: Set[IpAddress],
        count: Int,
        limit: Int
    ): List[(IpAddress, Vector[Int])] =
      def edge(r: Routes) =
        r.ranked.slice((limit - count).max(0), limit + count).iterator.map(_._2).toSet
      val changed =
        if ranked.sizeIs <= limit && before.ranked.sizeIs <= limit then touched
        else touched ++ edge(this) ++ edge(before)
      val last = ranked.take(limit).lastOption
      val order = ranked.ordering
      changed.iterator.map { ip =>
        val member =
          byAddress.get(ip).flatMap(_.headOption).exists(r => last.exists(order.lteq(r -> ip, _)))
        ip -> (if member then positions(ip) else Vector.empty)
      }.toList

  private[node] object Routes:
    val empty: Routes = Routes(Map.empty, SortedSet.empty)

  private def routes(position: Int, es: Vector[Either[IpAddress, DnsName]], ips: Addrs) =
    es.flatMap {
      case Left(ip) => Vector(ip)
      case Right(d) =>
        ips.getOrElse(d -> SocketFamily.Inet, Vector.empty) ++
          ips.getOrElse(d -> SocketFamily.Inet6, Vector.empty)
    }.zipWithIndex
      .map((ip, ordinal) => W49NodeEgress.addressKey(ip) -> (ordinal, position))

  private def routesOf(es: Entries, ips: Addrs) =
    Routes.empty.added(es.zipWithIndex.flatMap((pool, n) => routes(n, pool, ips)))

  private[node] final case class Known(targets: Targets, ips: Addrs):
    def prune(pools: Pools): Known = retain(pools, Known.empty)

    /** What the names of `pools` have here, and those of `settled`, what was known as the last poll
      * to run its course ended: a poll ended early forgets nothing for a list whose names it did
      * not get to (`retain`, `Diffusion/PoolRelays.hs:575-583` at ouroboros-network b658ab88).
      */
    def retain(pools: Pools, settled: Known): Known =
      val names = pools.iterator
        .flatMap(_.toVector.take(relayLimit))
        .collect { case LedgerRelay.Srv(n) =>
          service(n)
        }
        .toSet ++ settled.targets.keySet
      val retained = targets.view.filterKeys(names).toMap
      val domains =
        entries(pools, retained).iterator.flatten.collect { case Right(n) => n }.toSet ++
          settled.ips.keySet.map(_._1)
      Known(retained, ips.filter((key, _) => domains.contains(key._1)))

  private[node] object Known:
    val empty: Known = Known(Map.empty, Map.empty)

  private def definitive(failure: DnsLookupFailure): Boolean =
    failure.cause match
      case _: org.xbill.DNS.TextParseException => true
      case _ => PeerDns.failureKind(failure) == LocalRootDnsCache.DnsFailureKind.NameError

  private def families(own: NodeAddresses): Vector[SocketFamily] =
    if own.ipv4.isDefined && own.ipv6.isEmpty then Vector(SocketFamily.Inet)
    else if own.ipv4.isEmpty && own.ipv6.isDefined then Vector(SocketFamily.Inet6)
    else Vector(SocketFamily.Inet, SocketFamily.Inet6)

  private[node] def poll[F[_]: Async](
      pools: Pools,
      known: Ref[F, Known],
      dns: Resource[F, Option[PeerDns[F]]],
      own: NodeAddresses,
      pa: W49PoolAllowances[F, IpAddress, LedgerRelay],
      failed: PoolResolverFailure => F[Unit]
  ): F[FiniteDuration] =
    def retry(failure: PoolResolverFailure): F[FiniteDuration] =
      failed(failure).as(61.seconds)
    for
      previous <- known.get
      _ <- pa.rebuild(
        pools,
        routesOf(entries(pools, previous.targets), previous.ips).index(indexLimit)
      )
      delay <- resolvePools(pools, known, dns, own, pa)
        .flatMap {
          case Some(delay) => Async[F].pure(delay)
          case None        => retry(PoolResolverFailure.BadConfiguration)
        }
        .handleErrorWith(cause => retry(PoolResolverFailure.Resolver(cause)))
    yield delay

  private def resolvePools[F[_]: Async](
      pools: Pools,
      known: Ref[F, Known],
      dns: Resource[F, Option[PeerDns[F]]],
      own: NodeAddresses,
      pa: W49PoolAllowances[F, IpAddress, LedgerRelay]
  ): F[Option[FiniteDuration]] =
    val F = Async[F]
    val names = pools
      .flatMap(_.toVector.take(relayLimit).collect { case LedgerRelay.Srv(n) => service(n) })
      .distinct
      .sortBy(_.value)
    def withResolver[A](use: PeerDns[F] => F[A]): OptionT[F, A] =
      OptionT(dns.use(_.traverse(use)))
    (for
      answered <- OptionT.liftF(Ref.of[F, Boolean](false))
      _ <- withResolver { resolver =>
        names.parTraverseN(2) { name =>
          resolver.services(name).flatMap {
            case Right(rs) =>
              val targets = rs
                .sortBy(_.priority)
                .iterator
                .map(_.target)
                .filterNot(_ == DnsName.Root)
                .take(relayLimit)
                .toVector
              known
                .update(k => k.copy(targets = k.targets.updated(name, targets))) *> answered.set(
                true
              )
            case Left(PeerDnsError.InvalidName(_, _)) =>
              known.update(k => k.copy(targets = k.targets.removed(name))) *> answered.set(true)
            case Left(PeerDnsError.Lookup(failures))
                if failures.nonEmpty && failures.forall(definitive) =>
              known.update(k => k.copy(targets = k.targets.removed(name))) *> answered.set(true)
            case Left(PeerDnsError.Lookup(_)) => F.unit
          }
        }
      }
      srv <- OptionT.liftF(known.get)
      es = entries(pools, srv.targets)
      refs = es.zipWithIndex
        .flatMap((as, p) => as.collect { case Right(d) => d -> p })
        .groupMap(_._1)(_._2)
        .view
        .mapValues(_.distinct)
        .toMap
      initial = routesOf(es, srv.ips)
      _ <- OptionT.liftF(pa.reindex(initial.index(indexLimit)))
      table <- OptionT.liftF(Ref.of[F, Routes](initial))
      lock <- OptionT.liftF(Mutex[F])
      fs = families(own)
      _ <- withResolver { resolver =>
        refs.toVector
          .sortBy((d, ps) => (ps.minOption.getOrElse(Int.MaxValue), d.value))
          .parTraverseN(2) { (d, positions) =>
            val related = positions.flatMap(p => es.lift(p).map(p -> _))
            def affected(ips: Addrs) = related.flatMap((p, list) => routes(p, list, ips))
            fs.parTraverse(f => resolver.forFamily(d, f).tupleLeft(f)).flatMap { answers =>
              lock.lock.surround {
                for
                  before <- known.get
                  // a name error is the name's, not the record type's: with one, a type that failed
                  // otherwise keeps nothing either
                  gone = answers
                    .exists((_, r) => r.failures.nonEmpty && r.failures.forall(definitive))
                  ips = answers.foldLeft(before.ips) { case (m, (f, result)) =>
                    if result.failures.isEmpty then
                      m.updated(
                        d -> f,
                        result.records.iterator
                          .map(_.address)
                          .toSet
                          .toVector
                          .sorted
                          .take(addressLimit)
                      )
                    else if gone then m.removed(d -> f)
                    else m
                  }
                  _ <- answered
                    .set(true)
                    .whenA(answers.exists((_, r) => r.failures.forall(definitive)))
                  _ <- F.whenA(ips != before.ips) {
                    val gone = affected(before.ips)
                    val added = affected(ips)
                    val touched = (gone.iterator ++ added.iterator).map(_._1).toSet
                    // one step for a change of the setting, as the reference's one transaction: the
                    // index never shows what `known` does not
                    F.uncancelable(_ =>
                      for
                        old <- table.get
                        next = old.removed(gone).added(added)
                        _ <- pa.patchIndex(
                          next.changes(old, touched, gone.size + added.size, indexLimit)
                        )
                        _ <- table.set(next)
                        _ <- known.set(before.copy(ips = ips))
                      yield ()
                    )
                  }
                yield ()
              }
            }
          }
      }
      got <- OptionT.liftF(answered.get)
    yield
      if pools.isEmpty || ((names.nonEmpty || refs.nonEmpty) && !got) then 61.seconds
      else 4019.seconds).value

  /** The setting once it is another than `use`. */
  private def changed[F[_]: Async](
      setting: SignallingRef[F, UseLedgerPeers],
      use: UseLedgerPeers
  ): F[UseLedgerPeers] = setting.discrete.find(_ != use).compile.lastOrError

  /** `poll` under the setting `use` it began with, and when to poll again. A change of the setting
    * ends the poll, its lookups canceled and ended, and the next follows at once: none. Ledger
    * peers disabled, `clear` takes the pools' credit before the lookups have ended. Only a poll
    * that ran its course forgets the names its list has not (`Diffusion/PoolRelays.hs:328-370` at
    * ouroboros-network b658ab88).
    */
  private[node] def pollUnder[F[_]: Async](
      use: UseLedgerPeers,
      setting: SignallingRef[F, UseLedgerPeers],
      known: Ref[F, Known],
      settled: Known,
      pools: Pools,
      clear: F[Unit]
  )(poll: F[FiniteDuration]): F[Option[FiniteDuration]] =
    val F = Async[F]
    F.ref(false).flatMap { seen =>
      // a change once seen has ended the poll, and the credit goes whole, also where the poll's last
      // lookup comes back meanwhile: the reference sees the change and clears in one transaction
      val ended = changed(setting, use).flatMap { now =>
        F.uncancelable(_ => seen.set(true) *> clear.whenA(now == UseLedgerPeers.Disabled))
      }
      F.race(ended, poll)
        .flatMap(first =>
          seen.get.flatMap(ended =>
            first.toOption.filterNot(_ => ended) match
              case None        => known.update(_.retain(pools, settled)).as(None)
              case Some(delay) => known.update(_.prune(pools)).as(Some(delay))
          )
        )
    }

  def run[F[_]: Async](
      runtime: F[PeerNetwork.Runtime[F]],
      setting: SignallingRef[F, UseLedgerPeers],
      dns: Resource[F, Option[PeerDns[F]]],
      own: NodeAddresses,
      pa: W49PoolAllowances[F, IpAddress, LedgerRelay],
      failed: PoolResolverFailure => F[Unit]
  ): F[Nothing] =
    val F = Async[F]
    val clear = pa.rebuild(Vector.empty, Map.empty).void
    Ref.of[F, Known](Known.empty).flatMap { known =>
      F.tailRecM((LedgerPeersCache.empty[LedgerRelay], false, Known.empty)) {
        (cache, cleared, settled) =>
          runtime.flatMap { current =>
            val use = current.roots.ledger
            val next = use match
              case UseLedgerPeers.Disabled =>
                clear
                  .unlessA(cleared)
                  .as((cache, true, settled, Some(4019.seconds)))
              case UseLedgerPeers.Use(_) =>
                current.worker.egressPools(cache).flatMap { selected =>
                  val pools = selected.maps.big.entries.map(_._2.relays)
                  pollUnder(use, setting, known, settled, pools, clear)(
                    poll(pools, known, dns, own, pa, failed)
                  ).flatMap {
                    case None  => F.pure((selected, false, settled, None))
                    case delay => known.get.map((selected, false, _, delay))
                  }
                }
            next.flatMap { (selected, empty, held, wait) =>
              wait
                .traverse_(delay => F.race(F.sleep(delay), changed(setting, use)).void)
                .as(Left((selected, empty, held)))
            }
          }
      }
    }
