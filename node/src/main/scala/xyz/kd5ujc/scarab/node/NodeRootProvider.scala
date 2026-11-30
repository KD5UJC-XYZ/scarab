// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.data.NonEmptyVector
import cats.effect.{Async, Ref}
import cats.syntax.all.*
import com.comcast.ip4s.{Host, IpAddress, Port, SocketAddress}
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.ledger.LedgerRelay
import xyz.kd5ujc.scarab.network.selection.*
import xyz.kd5ujc.scarab.network.selection.Rng

/** What the local roots' DNS tells besides its answers (`TraceLocalRootPeers`,
  * `RootPeersDNS/LocalRootPeers.hs` of ouroboros-network c45735a5).
  */
enum LocalRootsTrace:
  /** The lookup of `domain` threw (`TraceLocalRootError`); the lookups start again at once. */
  case Error(domain: DnsName, cause: Throwable)

/** The roots the governor asks for, from the topology and from the ledger
  * (`requestPublicRootPeersImpl`, `Cardano/Network/PeerSelection/PeerSelectionActions.hs` 40-100,
  * and `Ouroboros/Network/PeerSelection/PeerSelectionActions.hs` 125-184):
  *
  *   - in the sensitive state (bootstrap peers in use and the ledger too old), the bootstrap peers
  *     and nothing else;
  *   - otherwise the ledger peers the worker draws ([[LedgerPeersWorker]]); when the ledger gives
  *     none (ledger peers off, the ledger not yet at the `useLedgerAfterSlot` slot, or no pool with
  *     a relay) the public roots of the topology;
  *   - a big-ledger request returns the big-ledger map, or configured public roots classified as
  *     ordinary extras when the worker falls back. Fallback discovery never increases big-ledger
  *     counts.
  *
  * A ledger relay is a peer address: an IP address, host name, or SRV name resolved by [[PeerDns]].
  * The answer of the ledger is good for [[LedgerPeerStake.ReRequestInterval]], whatever the TTLs of
  * the lookups behind it (`ttl = 5`, `LedgerPeers.hs` 315, ouroboros-network c45735a5): the time
  * the governor waits before it asks again when the answer added peers and it still needs more (an
  * answer that added none backs off instead). A request for the topology's public or bootstrap
  * roots, and the fallback to them, is good for its lookups' longest TTL (60 s when none
  * succeeded); each local-root DNS source refreshes at its own TTL or error retry interval.
  */
object NodeRootProvider:
  type Addr = SocketAddress[Host]

  /** A local root's name in its configured position: the group and the member, so a duplicate entry
    * of another group and a changed name each have a lookup of their own.
    */
  private[node] final case class LocalDnsKey(
      groupIndex: Int,
      sourceIndex: Int,
      input: RelayAccessPoint.Named
  )

  private[node] final case class LocalDnsEntry(key: LocalDnsKey, config: RootConfig)

  /** Roots supplied without DNS records use native `ttlForResults []`. */
  val ConfiguredTtl: FiniteDuration = PeerDns.ttlForResults(Vector.empty)

  /** A ledger relay as an access point (`prefixLedgerRelayAccessPoint`, `RelayAccessPoint.hs:
    * 312-321` at ouroboros-network c45735a5), none for one this node does not connect to: an SRV
    * domain, which [[resolveLedger]] prefixes and looks up itself, and the unspecified address. A
    * domain is a domain whatever its name: the reference makes `RelayAccessDomain` of a ledger
    * `SingleHostName` with its bytes (`relayToLedgerRelayAccessPoint`, ouroboros-consensus
    * 2416493b, `Shelley/Ledger/PeerSelection.hs:50-51`), and of a snapshot's domain with a `.`
    * appended, and looks it up, so a name that is not a host name, or one written as an IP address,
    * is looked up as any other.
    */
  private[node] def accessPoint(relay: LedgerRelay): Option[RelayAccessPoint] = relay match
    case LedgerRelay.Address(ip, port) =>
      for
        a <- IpAddress.fromBytes(ip.octets.toArray)
        if !a.toBytes.forall(_ == 0)
        p <- Port.fromInt(port.toInt)
      yield RelayAccessPoint.Address(a, p)
    case LedgerRelay.Domain(name, port) =>
      Port.fromInt(port.toInt).map(RelayAccessPoint.Domain(DnsName.fullyQualified(name), _))
    case LedgerRelay.Srv(_) => None

  /** Read one complete topology/worker snapshot for each request. Reload swaps this pair only after
    * the replacement topology, peer snapshot and worker have all been constructed. The configured
    * public roots are read again once the worker falls back to them, as the reference reads them
    * only after the ledger has answered that it has no peers to give (`requestPublicRootPeersImpl`,
    * ouroboros-network c45735a5,
    * `ouroboros-network/lib/Ouroboros/Network/PeerSelection/PeerSelectionActions.hs` 155-184, and
    * `RootPeersDNS/PublicRootPeers.hs` 82): an answer completes into the governor's state whatever
    * reload came while it was asked for (issue 810). The bootstrap peers are looked up as the
    * public roots are, none of them advertised (`requestConfiguredBootstrapPeers`,
    * `cardano-diffusion/lib/Cardano/Network/PeerSelection/PeerSelectionActions.hs:92-109` at
    * c5117705, 4646039f and 2f1c154f).
    */
  def dynamic[F[_]: Async](
      current: Ref[F, PeerNetwork.Runtime[F]],
      dns: PeerDns[F],
      rng: Ref[F, Rng]
  ): RootProvider[F, Addr] = new RootProvider[F, Addr]:
    def request(max: Int, bootstrap: Boolean) =
      current.get.flatMap { runtime =>
        val roots = runtime.roots
        if bootstrap then
          resolveRoots(
            roots.bootstrap.getOrElse(Vector.empty).distinct.map(_ -> false),
            dns,
            rng
          )
            .map { case (addresses, ttl) =>
              Some(PublicRoots(Set.empty, addresses.keySet, advertise = Map.empty) -> ttl)
            }
        else
          runtime.worker.request[LedgerKind.All](max).flatMap {
            case LedgerAnswer.FallBackToPublicRoots() =>
              current.get.map(_.roots).flatMap { latest =>
                resolveRoots(latest.public.toVector, dns, rng).map { case (addresses, ttl) =>
                  Some(
                    PublicRoots(addresses.keySet, Set.empty, advertise = advertised(addresses)) ->
                      ttl
                  )
                }
              }
            case LedgerAnswer.Picked(relays, _) =>
              resolveLedger(relays, dns, rng).map(addresses =>
                Some(
                  PublicRoots(Set.empty, Set.empty, addresses) -> LedgerPeerStake.ReRequestInterval
                )
              )
          }
      }

    def requestBigLedger(max: Int) =
      current.get.flatMap { runtime =>
        runtime.worker.request[LedgerKind.Big](max).flatMap {
          case LedgerAnswer.FallBackToPublicRoots() =>
            current.get.map(_.roots).flatMap { latest =>
              resolveRoots(latest.public.toVector, dns, rng)
                .map { case (addresses, ttl) =>
                  Some(
                    BigLedgerRoots.fromLedger(
                      None,
                      PublicRoots(
                        addresses.keySet,
                        Set.empty[Addr],
                        advertise = advertised(addresses)
                      )
                    ) -> ttl
                  )
                }
            }
          case LedgerAnswer.Picked(relays, _) =>
            resolveLedger(relays, dns, rng).map(addresses =>
              Some(
                BigLedgerRoots.fromLedger(
                  Some(addresses),
                  PublicRoots(Set.empty[Addr], Set.empty[Addr])
                ) -> LedgerPeerStake.ReRequestInterval
              )
            )
        }
      }

  /** The governor's advertise map: the addresses that may be advertised. */
  private def advertised(addresses: Map[Addr, Boolean]): Map[Addr, Boolean] =
    addresses.filter(_._2)

  /** `requestPublicRootPeers` (`RootPeersDNS/PublicRootPeers.hs:81-126` at ouroboros-network
    * c45735a5, `:80-119` at 4646039f): the addresses of `roots`, each with whether it may be
    * advertised, and the answer's TTL. An address root is taken as it is; a name root is looked up,
    * in the order of the names (`Map.assocs`, the `Ordering` of [[RelayAccessPoint.Named]]), and a
    * failed lookup adds nothing, whatever the name. When lookups give one address, the later name's
    * advertise is kept (`Map.fromList`), and a name's is kept over an address root's (`Map.union`,
    * left-biased). The TTL is the successful lookups' (`ttlForResults`): 60 s when none succeeded,
    * after which the governor backs off when the answer is empty.
    */
  private[node] def resolveRoots[F[_]: Async](
      roots: Vector[(RelayAccessPoint, Boolean)],
      dns: PeerDns[F],
      rng: Ref[F, Rng]
  ): F[(Map[Addr, Boolean], FiniteDuration)] =
    val fixed = roots.collect { case (address: RelayAccessPoint.Address, advertise) =>
      address.socketAddress -> advertise
    }
    val named = roots
      .collect { case (name: RelayAccessPoint.Named, advertise) => name -> advertise }
      .sortBy(_._1)
    named
      .traverse { case (root, advertise) =>
        resolveNamed(root, dns, rng).map((addresses, ttls) => (addresses.map(_ -> advertise), ttls))
      }
      .map { results =>
        val looked = results.flatMap(_._1).toMap
        (fixed.toMap ++ looked, PeerDns.ttlForResults(results.flatMap(_._2)))
      }

  /** One name root's addresses and their TTLs: none when its lookup fails. */
  private def resolveNamed[F[_]: Async](
      root: RelayAccessPoint.Named,
      dns: PeerDns[F],
      rng: Ref[F, Rng]
  ): F[(Vector[Addr], Vector[FiniteDuration])] = root match
    case RelayAccessPoint.Domain(name, port) => resolveDomain(name, port, dns)
    case RelayAccessPoint.Srv(name)          => resolveService(name, dns, rng)

  /** The DNS lookups named by the current topology: every name of every group, whatever it is, in
    * its configured position. The key preserves configured source identity, including duplicate
    * entries and group membership, so a changed name cannot inherit an old address set.
    */
  private[node] def localDnsEntries(
      groups: List[RootGroupSpec[RelayAccessPoint]]
  ): Vector[LocalDnsEntry] =
    groups.zipWithIndex.toVector.flatMap { case (group, groupIndex) =>
      group.members.zipWithIndex.toVector.collect {
        case ((named: RelayAccessPoint.Named, config), sourceIndex) =>
          LocalDnsEntry(LocalDnsKey(groupIndex, sourceIndex, named), config)
      }
    }

  /** The groups as the governor takes them (`getLocalRootPeersGroups`,
    * `RootPeersDNS/LocalRootPeers.hs:261-290` at ouroboros-network c45735a5): each address root as
    * it is, and each name replaced by the last successful answer of its lookup, none before one or
    * when every lookup failed. A failed source therefore retains its previous peers independently.
    */
  private[node] def localGroupsFromCache(
      groups: List[RootGroupSpec[RelayAccessPoint]],
      cache: LocalRootDnsCache.State[LocalDnsKey, Addr]
  ): List[RootGroupSpec[Addr]] =
    groups.zipWithIndex.map { case (group, groupIndex) =>
      val members = group.members.zipWithIndex.flatMap {
        case ((address: RelayAccessPoint.Address, config), _) =>
          List(address.socketAddress -> config)
        case ((named: RelayAccessPoint.Named, config), sourceIndex) =>
          val key = LocalDnsKey(groupIndex, sourceIndex, named)
          LocalRootDnsCache.snapshot(cache, key).toList.flatMap(_.values.map(_ -> config))
      }
      RootGroupSpec(group.hot, group.warm, members)
    }

  /** Resolve one configured local-root source into cache data. A partial A/AAAA answer succeeds;
    * only an answer with no addresses and lookup failures is a failure. SRV TTL replaces the
    * selected target's address TTLs, as in `DNSActions.hs`.
    */
  private[node] def resolveLocalDns[F[_]: Async](
      entry: LocalDnsEntry,
      dns: PeerDns[F],
      rng: Ref[F, Rng]
  ): F[LocalRootDnsCache.LookupResult[Addr]] =
    import LocalRootDnsCache.LookupResult

    def failed(failures: Vector[DnsLookupFailure]): LookupResult[Addr] =
      val errors = failures.map(PeerDns.failureKind)
      cats.data.NonEmptyList.fromList(errors.toList) match
        case Some(found) => LookupResult.Failure(found)
        case None        => LookupResult.Success(Vector.empty, Vector.empty)

    def addresses(name: DnsName, port: Port): F[LookupResult[Addr]] =
      dns.addresses(name).map { answer =>
        val peers = answer.records.map(record => SocketAddress[Host](record.address, port))
        if peers.nonEmpty then LookupResult.Success(peers, answer.records.map(_.ttl))
        else if answer.failures.nonEmpty then failed(answer.failures)
        else LookupResult.Success(Vector.empty, Vector.empty)
      }

    entry.key.input match
      case RelayAccessPoint.Domain(name, port) => addresses(name, port)
      case RelayAccessPoint.Srv(domain) =>
        val name = srvQuery(domain)
        dns.services(name).flatMap {
          case Left(PeerDnsError.Lookup(failures)) => Async[F].pure(failed(failures))
          case Left(_) => Async[F].pure(LookupResult.Success(Vector.empty, Vector.empty))
          case Right(records) =>
            rng
              .modify { current =>
                PeerDns.selectService(records, current) match
                  case Left(_)                => current -> Option.empty[DnsServiceRecord]
                  case Right((service, next)) => next -> Some(service)
              }
              .flatMap {
                case None => Async[F].pure(LookupResult.Success(Vector.empty, Vector.empty))
                case Some(service) =>
                  dns.addresses(service.target).map { answer =>
                    val peers = answer.records.flatMap { record =>
                      Port
                        .fromInt(service.port)
                        .map(port => SocketAddress[Host](record.address, port))
                    }
                    if peers.nonEmpty then
                      LookupResult.Success(peers, Vector.fill(peers.size)(service.ttl))
                    else if answer.failures.nonEmpty then failed(answer.failures)
                    else LookupResult.Success(Vector.empty, Vector.empty)
                  }
              }
        }

  /** A domain's addresses, each with `port`, and their TTLs (`dispatchLookupWithTTL`,
    * `RootPeersDNS/DNSActions.hs:509-513` at ouroboros-network c45735a5): none when both lookups
    * fail, a name that cannot be looked up among them ([[PeerDns]]).
    */
  private def resolveDomain[F[_]: Async](
      name: DnsName,
      port: Port,
      dns: PeerDns[F]
  ): F[(Vector[Addr], Vector[FiniteDuration])] =
    dns.addresses(name).map { answer =>
      (
        answer.records.map(record => SocketAddress[Host](record.address, port)),
        answer.records.map(_.ttl)
      )
    }

  /** The SRV prefix put in front of a ledger relay's SRV domain (`srvPrefix`,
    * `Cardano/Network/Diffusion/Configuration.hs` 84, ouroboros-network 4646039f).
    */
  private val LedgerSrvPrefix = "_cardano._tcp"

  /** The domain of a drawn ledger relay as the reference keys its lookups (`resolveLedgerPeers`,
    * `RootPeersDNS/LedgerPeers.hs` 81-86): the bytes the ledger gives, unnormalised, an SRV domain
    * with the SRV prefix and a dot in front of it, always (`prefixLedgerRelayAccessPoint`,
    * `RelayAccessPoint.hs` 329-338). `x` and `x.` are two domains, as they are two keys there.
    */
  private final case class LedgerDomain(bytes: String)

  /** A drawn ledger relay as `pickDomainAddrs` takes it (`partitionPeer`, `LedgerPeers.hs`
    * 371-382): an IP relay's address as it is, or a domain and the addresses its lookup gave.
    */
  private enum Drawn:
    case Address(peer: Option[Addr])
    case Named(domain: LedgerDomain, addresses: Vector[Addr])

  /** The ledger relays the worker drew, as peer addresses (`LedgerPeers.hs` 334-368 and
    * `RootPeersDNS/LedgerPeers.hs` 72-109, ouroboros-network 4646039f, as at c45735a5). Two
    * generators are split from the provider's (`splitGen`, `LedgerPeers.hs` 337 and 350): one that
    * every SRV lookup of the request chooses its target with, so identical answers choose the same
    * target (`DNSActions.hs` 427-477), and one that draws the addresses. An IP relay is taken as it
    * is. The addresses of each drawn domain are put together from every drawn relay of it, a failed
    * lookup adding none, and one of them is drawn at random (`pickDomainAddrs`): a drawn domain
    * gives at most one address, however many its DNS answers hold. The lookups still run one after
    * another. Their TTLs are not the answer's: the reference gives every ledger answer the fixed
    * re-request interval (`ttl = 5`, `LedgerPeers.hs` 315, ouroboros-network c45735a5), which the
    * providers attach ([[LedgerPeerStake.ReRequestInterval]]).
    */
  private[node] def resolveLedger[F[_]: Async](
      relays: Vector[LedgerRelay],
      dns: PeerDns[F],
      rng: Ref[F, Rng]
  ): F[Set[Addr]] =
    rng
      .modify { current =>
        val (rest, resolver) = current.split
        val (next, picking) = rest.split
        next -> (resolver, picking)
      }
      .flatMap { (resolver, picking) =>
        relays
          .traverse {
            case LedgerRelay.Srv(name) =>
              val domain = LedgerDomain(s"$LedgerSrvPrefix.$name")
              DnsName.from(domain.bytes) match
                case Left(_) => Async[F].pure(Option.empty[Drawn])
                case Right(query) =>
                  serviceAddresses(
                    query,
                    dns,
                    records =>
                      Async[F].pure(PeerDns.selectService(records, resolver).toOption.map(_._1))
                  ).map((addresses, _) => Some(Drawn.Named(domain, addresses)))
            case relay @ LedgerRelay.Address(_, _) =>
              Async[F].pure(Some(Drawn.Address(accessPoint(relay).collect {
                case address: RelayAccessPoint.Address => address.socketAddress
              })))
            case relay @ LedgerRelay.Domain(name, _) =>
              accessPoint(relay).collect { case domain: RelayAccessPoint.Domain => domain } match
                case None => Async[F].pure(Option.empty[Drawn])
                case Some(domain) =>
                  resolveDomain(domain.name, domain.port, dns)
                    .map((addresses, _) => Some(Drawn.Named(LedgerDomain(name), addresses)))
          }
          .map { results =>
            val drawn = results.flatten
            val plain = drawn.flatMap {
              case Drawn.Address(peer) => peer.toVector
              case Drawn.Named(_, _)   => Vector.empty
            }
            val named = drawn.flatMap {
              case Drawn.Address(_)           => Vector.empty
              case Drawn.Named(domain, peers) => Vector(domain -> peers)
            }
            val byDomain = named.groupMap(_._1)(_._2)
            val candidates = named
              .map(_._1)
              .distinct
              .flatMap(domain =>
                NonEmptyVector.fromVector(byDomain.getOrElse(domain, Vector.empty).flatten.distinct)
              )
            candidates
              .foldLeft(picking -> plain.toSet) { case ((generator, picked), addresses) =>
                val (index, next) = generator.uniformR(0L, addresses.length - 1L)
                next -> (picked ++ addresses.toVector.lift(index.toInt))
              }
              ._2
          }
      }

  /** The SRV query of a topology's SRV domain: the name with `_cardano._tcp.` in front unless it
    * starts with it, whatever the name is, so a name that is not a valid one fails at its lookup,
    * not as an empty answer: `PeerDns` refuses it before any query, as dns-4.2.0 does
    * (`Network/DNS/Transport.hs:81-83, 237-245`), and a local root then backs off as the
    * reference's does on an error that is not `NameError` (`ttlForDnsError`,
    * `RootPeersDNS/LocalRootPeers.hs: 306-308` at ouroboros-network c45735a5). The prefix is this
    * node's: the reference looks a topology's SRV domain up as written (`dispatchLookupWithTTL`,
    * `RootPeersDNS/DNSActions.hs:514` at c45735a5), and puts the prefix only before a ledger
    * relay's (`prefixLedgerRelayAccessPoint`).
    */
  private def srvQuery(domain: DnsName): DnsName =
    val prefix = "_cardano._tcp."
    if domain.value.startsWith(prefix) then domain
    else DnsName.fullyQualified(s"$prefix${domain.value}")

  private[node] def resolveService[F[_]: Async](
      domain: DnsName,
      dns: PeerDns[F],
      rng: Ref[F, Rng]
  ): F[(Vector[Addr], Vector[FiniteDuration])] =
    val name = srvQuery(domain)
    serviceAddresses(
      name,
      dns,
      records =>
        rng.modify { current =>
          PeerDns.selectService(records, current) match
            case Left(_)                => current -> Option.empty[DnsServiceRecord]
            case Right((service, next)) => next -> Some(service)
        }
    )

  /** The addresses of the SRV target `select` chooses among `query` 's records, each with the
    * record's port and TTL (`srvRecordLookupWithTTL`, `DNSActions.hs` 427-477): none when the
    * lookup fails or no target is usable.
    */
  private def serviceAddresses[F[_]: Async](
      query: DnsName,
      dns: PeerDns[F],
      select: Vector[DnsServiceRecord] => F[Option[DnsServiceRecord]]
  ): F[(Vector[Addr], Vector[FiniteDuration])] =
    dns.services(query).flatMap {
      case Left(_) => Async[F].pure(Vector.empty[Addr] -> Vector.empty[FiniteDuration])
      case Right(records) =>
        select(records).flatMap {
          case None => Async[F].pure(Vector.empty[Addr] -> Vector.empty[FiniteDuration])
          case Some(service) =>
            dns.addresses(service.target).map { answer =>
              val addresses = answer.records.flatMap { record =>
                Port
                  .fromInt(service.port)
                  .map(port => SocketAddress[Host](record.address, port))
              }
              addresses -> addresses.map(_ => service.ttl)
            }
        }
    }
