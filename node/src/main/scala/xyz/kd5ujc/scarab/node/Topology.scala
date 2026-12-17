// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import xyz.kd5ujc.scarab.ledger.{ConfigError, ConfigProblem, TopologyNumberField}
import xyz.kd5ujc.scarab.ledger.json.{AesonFile, FromJson, NumberError}
import cats.syntax.all.*
import com.comcast.ip4s.Port
import io.circe.{ACursor, Decoder, Json}
import java.nio.file.{Files, Path}
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.network.selection.{AfterSlot, DiffusionMode, UseLedgerPeers}

/** A group of `localRoots`: peers the operator names. `hotValency` (`valency` in the older
  * spelling) is how many of them the reference keeps active; this node follows every one of them.
  * Both valencies are the reference's `Int`, 64 bits wide, of any sign, as the file writes them
  * (`HotValency` and `WarmValency`, `State/LocalRootPeers.hs:78-87`, ouroboros-network c45735a5,
  * 4646039f and 2f1c154f); the governor fits them to the group ([[RootGroupSpec]]).
  */
final case class LocalRoots(
    accessPoints: Vector[RelayAccessPoint],
    advertise: Boolean,
    hotValency: Long,
    warmValency: Long,
    trustable: Boolean,
    behindFirewall: Boolean,
    diffusionMode: DiffusionMode
)

/** A group of `publicRoots`: its access points, in the file's order, and whether they may be
  * advertised (`RootConfig`, `ouroboros-network/lib/Ouroboros/Network/Diffusion/Topology.hs:68-75`
  * at ouroboros-network c45735a5).
  */
final case class PublicRoots(accessPoints: Vector[RelayAccessPoint], advertise: Boolean)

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
    bootstrapPeers: Option[Vector[RelayAccessPoint]],
    useLedgerAfterSlot: UseLedgerPeers,
    peerSnapshotFile: Option[String]
)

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
    * RelayAccessPoint.hs:64-85` at ouroboros-network c45735a5 and 2f1c154f, `:66-87` at 4646039f):
    * `{"address": ..., "port": ...}`, the port read by `parseMaybe (o .: "port")` as an `Int`
    * ([[FromJson.int]]). A port that is absent, or that `FromJSON Int` refuses (`null`, a string, a
    * fraction, a number beyond 64 bits), is no port, and the address is an SRV domain. With a port,
    * the address is an IP address, and the unspecified address (0.0.0.0, ::) is never a destination
    * (`isValidDestinationIPAddr`), or else a domain. A name, of an SRV domain or a domain, is kept
    * as written with a `.` appended ([[DnsName.fullyQualified]]), whatever it is: a name that is
    * not a valid one is not refused here, and only its lookup fails, as the reference's does
    * ([[PeerDns]]). A port outside 0 to 65535, which the reference wraps into a `PortNumber`
    * (`fromIntegral`), is refused here, as the peer snapshot's relays' are, the standing rule on
    * the reference's wraps (REF-2 (c)). An address is told from a domain as the reference tells
    * them apart, with `readMaybe` of the `Read IP` of iproute-1.7.15, which cardano-node 11.1.3,
    * 11.2.1 and b9c1dbea all link ([[ReadIp]], #1558): `1.2.3.4.` and `0.0.0.0.` are domains, and
    * `" 1.2.3.4"` is an address.
    */
  private def relayAccessPoint(j: Json): Either[ConfigError, RelayAccessPoint] =
    val c = j.hcursor
    field[String](c, "address").flatMap { address =>
      c.downField("port").focus.flatMap(p => FromJson.int(p).toOption.map(p -> _)) match
        case None => Right(RelayAccessPoint.Srv(DnsName.fullyQualified(address)))
        case Some((written, number)) =>
          Option
            .when(number.isValidInt)(number.toInt)
            .flatMap(Port.fromInt)
            .toRight(ConfigError(ConfigProblem.TopologyPort(written)))
            .flatMap { port =>
              ReadIp.readMaybe(address) match
                case Some(ip) if ip.toBytes.forall(_ == 0) =>
                  bad(ConfigProblem.UnspecifiedDestination(ip.toString))
                case Some(ip) => Right(RelayAccessPoint.Address(ip, port))
                case None => Right(RelayAccessPoint.Domain(DnsName.fullyQualified(address), port))
            }
    }

  private def accessPoints(c: ACursor): Either[ConfigError, Vector[RelayAccessPoint]] =
    field[Vector[Json]](c, "accessPoints").flatMap(_.traverse(relayAccessPoint))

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
      points <- accessPoints(c)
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
    yield LocalRoots(points, advertise, hot, warm, trustable, firewall, mode)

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
    (accessPoints(c), optional[Boolean](c, "advertise").map(_.getOrElse(false)))
      .mapN(PublicRoots.apply)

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
  def parse(bytes: Bytes): Either[ConfigError, Topology] =
    // `eitherDecode` (`TopologyP2P.hs:61` at cardano-node 11.1.3, 11.2.4 and 2d43d1c5): the file's
    // bytes read by aeson's grammar, the instance, then the check for input after the value ([[AesonFile.decodeStrict]]); the
    // trustable-peer check follows the decode (`:63-64`)
    for
      topology <- AesonFile.decodeStrict(bytes)(decode)(e =>
        ConfigError(ConfigProblem.AesonSyntax("topology", e))
      )
      // as `isValidTrustedPeerConfiguration` (cardano-diffusion 1.1.1.0, c5117705f,
      // `cardano-diffusion/lib/Cardano/Network/Diffusion/Topology.hs` 19-40): an empty bootstrap
      // list needs a trustable local root group that names at least one access point
      _ <- Either.cond(
        topology.bootstrapPeers.forall(_.nonEmpty) ||
          topology.localRoots.exists(g => g.trustable && g.accessPoints.nonEmpty),
        (),
        ConfigError(ConfigProblem.UntrustedBootstrap)
      )
    yield topology

  private def decode(json: Json): Either[ConfigError, Topology] =
    val c = json.hcursor
    for
      _ <- Either.cond(
        json.isObject,
        (),
        ConfigError(ConfigProblem.ExpectedObject("topology", json))
      )
      locals <- field[Vector[Json]](c, "localRoots").flatMap(_.traverse(localRoots))
      publics <- field[Vector[Json]](c, "publicRoots").flatMap(_.traverse(publicRoots))
      bootstrap <- optional[Vector[Json]](c, "bootstrapPeers")
        .flatMap(_.traverse(_.traverse(relayAccessPoint)))
      ledger <- ledgerPeers(c)
      snapshot <- optional[String](c, "peerSnapshotFile")
    yield Topology(locals, publics, bootstrap, ledger, snapshot)

  def read(path: Path): Either[ConfigError, Topology] =
    Either
      .catchNonFatal(Bytes.fromArray(Files.readAllBytes(path)))
      .leftMap(e => ConfigError(ConfigProblem.FileRead(path.toString, e)))
      .flatMap(parse)
