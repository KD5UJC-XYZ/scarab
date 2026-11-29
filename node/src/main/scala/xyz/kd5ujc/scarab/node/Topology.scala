// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import xyz.kd5ujc.scarab.ledger.{ConfigError, ConfigProblem, TopologyNumberField}
import xyz.kd5ujc.scarab.ledger.json.{FromJson, NumberError}
import cats.syntax.all.*
import com.comcast.ip4s.{Host, IpAddress, Port, SocketAddress}
import io.circe.{ACursor, Decoder, Json, parser}
import java.nio.file.{Files, Path}
import xyz.kd5ujc.scarab.network.selection.{AfterSlot, DiffusionMode, UseLedgerPeers}

/** A relay as a topology file writes it: `{"address": "host-or-ip", "port": 3001}`. */
final case class AccessPoint(host: Host, port: Port):
  def socketAddress: SocketAddress[Host] = SocketAddress(host, port)
  override def toString: String = s"$host:$port"

/** A group of `localRoots`: peers the operator names. `hotValency` (`valency` in the older
  * spelling) is how many of them the reference keeps active; this node follows every one of them.
  * Both valencies are the reference's `Int`, 64 bits wide, of any sign, as the file writes them
  * (`HotValency` and `WarmValency`, `State/LocalRootPeers.hs:78-87`, ouroboros-network c45735a5,
  * 4646039f and 2f1c154f); the governor fits them to the group ([[RootGroupSpec]]).
  */
final case class LocalRoots(
    accessPoints: Vector[AccessPoint],
    advertise: Boolean,
    hotValency: Long,
    warmValency: Long,
    trustable: Boolean,
    behindFirewall: Boolean,
    diffusionMode: DiffusionMode,
    srvAccessPoints: Vector[DnsName] = Vector.empty
)

/** A group of `publicRoots`. */
final case class PublicRoots(
    accessPoints: Vector[AccessPoint],
    advertise: Boolean,
    srvAccessPoints: Vector[DnsName] = Vector.empty
)

/** A P2P topology (`topology.json`), as `cardano-node` reads it (`Cardano.Node.Configuration.
  * TopologyP2P`): `localRoots` and `publicRoots` are required, `bootstrapPeers` (a list, or null
  * for none), `useLedgerAfterSlot` and `peerSnapshotFile` are optional. The node follows the peers
  * of the local roots and the bootstrap peers (and the public roots when there are none of those);
  * with `useLedgerAfterSlot` (a number above 0: after that slot; 0: always; below 0 or absent:
  * never) it also takes ledger peers and big ledger peers from the stake pool relays of its ledger
  * state, or of the `peerSnapshotFile` ([[xyz.kd5ujc.scarab.network.selection.UseLedgerPeers]]). It
  * has no peer sharing, so that field is read and recorded.
  *
  * @param bootstrapPeers
  *   `None` when the file says `null` or leaves the key out (bootstrap peers off).
  */
final case class Topology(
    localRoots: Vector[LocalRoots],
    publicRoots: Vector[PublicRoots],
    bootstrapPeers: Option[Vector[AccessPoint]],
    useLedgerAfterSlot: UseLedgerPeers,
    peerSnapshotFile: Option[String],
    bootstrapSrvPeers: Vector[DnsName] = Vector.empty
):
  /** The peers to follow, in order and without repeats: local roots, bootstrap peers, and, when
    * there are none of either, the public roots.
    */
  def peers: Vector[SocketAddress[Host]] =
    val configured = localRoots.flatMap(_.accessPoints) ++ bootstrapPeers.getOrElse(Vector.empty)
    val hasConfigured = configured.nonEmpty || localRoots.exists(_.srvAccessPoints.nonEmpty) ||
      bootstrapSrvPeers.nonEmpty
    val all = if hasConfigured then configured else publicRoots.flatMap(_.accessPoints)
    all.map(_.socketAddress).distinct

object Topology:
  private def bad[A](problem: ConfigProblem): Either[ConfigError, A] =
    Left(ConfigError(problem))

  private def field[A: Decoder](c: ACursor, name: String): Either[ConfigError, A] =
    c.downField(name).as[A].leftMap(e => ConfigError(ConfigProblem.JsonField("topology", name, e)))

  private def optional[A: Decoder](c: ACursor, name: String): Either[ConfigError, Option[A]] =
    c.downField(name).focus.filterNot(_.isNull).traverse { j =>
      j.as[A].leftMap(e => ConfigError(ConfigProblem.JsonField("topology", name, e)))
    }

  /** `FromJSON RelayAccessPoint` (`ouroboros-network/api/lib/Ouroboros/Network/PeerSelection/
    * RelayAccessPoint.hs:64-89` at ouroboros-network c45735a5 and 2f1c154f, `:66-106` at 4646039f):
    * `{"address": ..., "port": ...}`, the port read by `parseMaybe (o .: "port")` as an `Int`
    * ([[FromJson.int]]). A port that is absent, or that `FromJSON Int` refuses (`null`, a string, a
    * fraction, a number beyond 64 bits), is no port, and the address is an SRV name, whatever it
    * is, kept as written with a `.` appended ([[DnsName.fullyQualified]]): a name that is not a
    * valid one is not refused here, and only its lookup fails, as the reference's does. With a
    * port, the address is an IP address or a domain, and the unspecified address (0.0.0.0, ::) is
    * never a destination (`isValidDestinationIPAddr`). A port outside 0 to 65535, which the
    * reference wraps into a `PortNumber` (`fromIntegral`), is refused here, as the peer snapshot's
    * relays' are, the standing rule on the reference's wraps (REF-2 (c)). The reference tells an
    * address from a domain with `readMaybe` of the `Read IP` of iproute-1.7.15, which cardano-node
    * 11.1.3, 11.2.1 and b9c1dbea all link, as each release binary's unit ids name it; this reader
    * still tells them apart as ip4s does (#1558).
    */
  private def relayAccessPoint(j: Json): Either[ConfigError, Either[AccessPoint, DnsName]] =
    val c = j.hcursor
    field[String](c, "address").flatMap { address =>
      c.downField("port").focus.flatMap(p => FromJson.int(p).toOption.map(p -> _)) match
        case None => Right(Right(DnsName.fullyQualified(address)))
        case Some((written, number)) =>
          for
            port <- Option
              .when(number.isValidInt)(number.toInt)
              .flatMap(Port.fromInt)
              .toRight(ConfigError(ConfigProblem.TopologyPort(written)))
            host <- Host
              .fromString(address.stripSuffix("."))
              .toRight(ConfigError(ConfigProblem.TopologyHost(address)))
            _ <- host match
              case ip: IpAddress if ip.toBytes.forall(_ == 0) =>
                bad(ConfigProblem.UnspecifiedDestination(ip.toString))
              case _ => Right(())
          yield Left(AccessPoint(host, port))
    }

  private def mixedAccessPoints(
      c: ACursor
  ): Either[ConfigError, (Vector[AccessPoint], Vector[DnsName])] =
    field[Vector[Json]](c, "accessPoints").flatMap(parseMixedAccessPoints)

  private def parseMixedAccessPoints(
      json: Vector[Json]
  ): Either[ConfigError, (Vector[AccessPoint], Vector[DnsName])] =
    json
      .traverse(relayAccessPoint)
      .map { points =>
        (points.collect { case Left(point) => point }, points.collect { case Right(name) => name })
      }

  /** `localRootPeersGroupFromJSON` (`ouroboros-network/orphan-instances/Ouroboros/Network/
    * OrphanInstances.hs:142-160` at ouroboros-network c45735a5, `:143-161` at 4646039f, `:145-163`
    * at 2f1c154f), in its order: the hot valency first, `o .: "valency" <|> o .: "hotValency"`, so
    * a `valency` that is absent or that `FromJSON Int` refuses falls back to `hotValency`, whose
    * refusal is the group's; then the access points, and `o .:? "warmValency" .!= WarmValency v`,
    * absent or `null` the hot valency. The valencies are `FromJSON HotValency` and `WarmValency`,
    * an `Int` each (`:274-281` at c45735a5; [[FromJson.int]]).
    */
  private def localRoots(j: Json): Either[ConfigError, LocalRoots] =
    val c = j.hcursor
    def hotAt(key: String): Either[ConfigError, Long] =
      c.downField(key)
        .focus
        .toRight(ConfigError(ConfigProblem.MissingValency))
        .flatMap(valency(TopologyNumberField.HotValency))
    for
      hot <- hotAt("valency").orElse(hotAt("hotValency"))
      accessPoints <- mixedAccessPoints(c)
      points = accessPoints._1
      srv = accessPoints._2
      advertise <- optional[Boolean](c, "advertise").map(_.getOrElse(false))
      firewall <- optional[Boolean](c, "behindFirewall").map(_.getOrElse(false))
      warm <- c
        .downField("warmValency")
        .focus
        .filterNot(_.isNull)
        .fold(Right(hot))(valency(TopologyNumberField.WarmValency))
      mode <- optional[String](c, "diffusionMode").flatMap(m =>
        diffusionMode(m.getOrElse("InitiatorAndResponder"))
      )
      trustable <- optional[Boolean](c, "trustable").map(_.getOrElse(false))
    yield LocalRoots(points, advertise, hot, warm, trustable, firewall, mode, srv)

  /** `diffusionMode` of a local root group, as `cardano-node` names the two modes. */
  private def diffusionMode(name: String): Either[ConfigError, DiffusionMode] = name match
    case "InitiatorOnly"         => Right(DiffusionMode.InitiatorOnly)
    case "InitiatorAndResponder" => Right(DiffusionMode.InitiatorAndResponder)
    case other =>
      Left(
        ConfigError(
          ConfigProblem.Selection(
            "topology diffusionMode",
            other,
            Set("InitiatorOnly", "InitiatorAndResponder")
          )
        )
      )

  private def publicRoots(j: Json): Either[ConfigError, PublicRoots] =
    val c = j.hcursor
    (mixedAccessPoints(c), optional[Boolean](c, "advertise").map(_.getOrElse(false)))
      .mapN { case ((points, srv), advertise) => PublicRoots(points, advertise, srv) }

  private def valency(field: TopologyNumberField)(j: Json): Either[ConfigError, Long] =
    FromJson.int(j).leftMap(e => ConfigError(ConfigProblem.TopologyNumber(field, e)))

  /** `o .:? "useLedgerAfterSlot" .!= DontUseLedgerPeers` and `FromJSON UseLedgerPeers`
    * (`ouroboros-network/orphan-instances/Ouroboros/Network/OrphanInstances.hs:214, 249-256` at
    * ouroboros-network c45735a5, `:215, 250-257` at 4646039f, `:217, 252-259` at 2f1c154f): absent
    * or `null` is off; any JSON number, unbounded, is compared with 0 (the sign of its
    * coefficient), so a positive one is after the slot `floor` makes of it, a `SlotNo`, a `Word64`
    * ([[json.Scientific.floorWord64]]: `0.5` is after slot 0); 0 is always and a negative number
    * never. Anything else is refused. A number from 2^64 up, whose floor the reference wraps into
    * the `Word64` silently (`2^64` would be after slot 0), is refused as
    * [[json.NumberError.FloorBeyondWord64]]: an Improvement of that defect (REF-2 (c)), as the
    * owner's row 23 of #474 made the relay port's wrap a refusal
    * (https://github.com/KD5UJC-XYZ/scarab/issues/474#issuecomment-7110675460); fractional and
    * negative values keep the reference's `floor` and sign.
    */
  private def ledgerPeers(c: ACursor): Either[ConfigError, UseLedgerPeers] =
    c.downField("useLedgerAfterSlot").focus.filterNot(_.isNull) match
      case None => Right(UseLedgerPeers.Disabled)
      case Some(j) =>
        def refused(e: NumberError) =
          ConfigError(ConfigProblem.TopologyNumber(TopologyNumberField.UseLedgerAfterSlot, e))
        FromJson
          .scientific(j)
          .leftMap(refused)
          .flatMap(slot =>
            slot.coefficient.signum match
              case 1 =>
                slot.floorWord64
                  .map(floor => UseLedgerPeers.Use(AfterSlot.After(floor.toBigInt)))
                  .toRight(refused(NumberError.FloorBeyondWord64(slot)))
              case 0 => Right(UseLedgerPeers.Use(AfterSlot.Always))
              case _ => Right(UseLedgerPeers.Disabled)
          )

  /** Read a topology as `FromJSON (NetworkTopology UseBootstrapPeers PeerTrustable)` reads it
    * (`cardano-diffusion/orphan-instances/Cardano/Network/OrphanInstances.hs:117-120` at
    * ouroboros-network c5117705 for 11.1, `:103-106` at 4646039f for 11.2 and 2f1c154f for Leios),
    * that is `networkTopologyFromJSON` (`ouroboros-network/orphan-instances/Ouroboros/Network/
    * OrphanInstances.hs:205-216` at c45735a5, `:206-217` at 4646039f, `:208-219` at 2f1c154f): an
    * object of which only `localRoots`, `publicRoots`, `useLedgerAfterSlot`, `peerSnapshotFile` and
    * `bootstrapPeers` are read, every other key ignored, the legacy `Producers` among them. A file
    * with `Producers` and the P2P roots is read as one without it; a file with `Producers` alone
    * has no `localRoots`, and is refused for that, as any file without them. The same under every
    * build: cardano-node 11.1.3, 11.2.1 (90bc1cd9) and b9c1dbea decode the file with this instance
    * and look at no other key (`cardano-node/src/Cardano/Node/Configuration/TopologyP2P.hs:58-61`,
    * the same file at the three), and a refusal stops the start (`readTopologyFileOrError`,
    * `:145-151`).
    */
  def parse(text: String): Either[ConfigError, Topology] =
    for
      json <- parser.parse(text).leftMap(e => ConfigError(ConfigProblem.JsonSyntax("topology", e)))
      c = json.hcursor
      _ <- Either.cond(
        json.isObject,
        (),
        ConfigError(ConfigProblem.ExpectedObject("topology", json))
      )
      locals <- field[Vector[Json]](c, "localRoots").flatMap(_.traverse(localRoots))
      publics <- field[Vector[Json]](c, "publicRoots").flatMap(_.traverse(publicRoots))
      bootstrap <- optional[Vector[Json]](c, "bootstrapPeers")
        .flatMap(_.traverse(parseMixedAccessPoints))
      ledger <- ledgerPeers(c)
      snapshot <- optional[String](c, "peerSnapshotFile")
      // as `isValidTrustedPeerConfiguration` (cardano-diffusion 1.1.1.0, c5117705f,
      // `cardano-diffusion/lib/Cardano/Network/Diffusion/Topology.hs` 19-40): an empty bootstrap
      // list needs a trustable local root group that names at least one access point
      _ <- Either.cond(
        bootstrap.forall { case (fixed, srv) => fixed.nonEmpty || srv.nonEmpty } ||
          locals.exists(g =>
            g.trustable && (g.accessPoints.nonEmpty || g.srvAccessPoints.nonEmpty)
          ),
        (),
        ConfigError(ConfigProblem.UntrustedBootstrap)
      )
    yield Topology(
      locals,
      publics,
      bootstrap.map(_._1),
      ledger,
      snapshot,
      bootstrap.fold(Vector.empty[DnsName])(_._2)
    )

  def read(path: Path): Either[ConfigError, Topology] =
    Either
      .catchNonFatal(new String(Files.readAllBytes(path), "UTF-8"))
      .leftMap(e => ConfigError(ConfigProblem.FileRead(path.toString, e)))
      .flatMap(parse)
