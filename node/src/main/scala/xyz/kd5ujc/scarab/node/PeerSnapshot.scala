// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import xyz.kd5ujc.scarab.codec.DomainError
import cats.data.NonEmptyVector
import cats.syntax.all.*
import io.circe.{ACursor, Json}
import java.nio.file.{Files, Path}
import xyz.kd5ujc.scarab.codec.{Bytes, Rational}
import xyz.kd5ujc.scarab.ledger.{LedgerRelay, RelayIp, RelayPort}
import xyz.kd5ujc.scarab.ledger.json.{AesonFile, FromJson, NativeJson, NumberError}
import xyz.kd5ujc.scarab.network.selection.{
  AccPoolStake,
  AfterSlot,
  ConsensusMode,
  LedgerPeerSnapshot,
  PoolStake,
  SnapshotPoint,
  SnapshotPool,
  UseLedgerPeers,
  WithOrigin
}
import xyz.kd5ujc.scarab.protocol.ReferenceBuild

/** Why a peer snapshot file could not be read. `where` is the JSON path of the part at fault. */
enum PeerSnapshotError extends DomainError:
  case Unreadable(path: String, cause: Throwable)

  /** Refused before the snapshot's instance reads it, or for input after its value ([[AesonFile]]).
    */
  case NotJson(cause: NativeJson.DecodeError)

  /** A required field is absent. */
  case Missing(where: String)

  /** A field is present and of the wrong type or outside its range. */
  case Malformed(where: String)

  /** A number at `where` that its reference type's `FromJSON` refuses: a stake's `Rational`
    * ([[FromJson.ratio]]), the `NetworkMagic` 's `Word32` ([[FromJson.word]]) or a slot's `Word64`
    * ([[FromJson.word64]]).
    */
  case Number(where: String, cause: NumberError)

  /** `version` / `NodeToClientVersion` names a format this node does not read. */
  case UnsupportedVersion(version: BigInt)

  /** Pool `index` has no relay (the reference reads `relays` as a `NonEmpty`). */
  case NoRelays(index: Int)

  /** The refusal as the node shows it: [[NotJson]] as `readPeerSnapshotFile` 's `handler` shows
    * aeson's message (`TopologyP2P.hs:158-164` at cardano-node 11.1.3, 11.2.4 and 2d43d1c5), the
    * others by their case.
    */
  def message: String = this match
    case NotJson(cause) =>
      s"Cardano.Node.Configuration.TopologyP2P.readPeerSnapshotFile: ${cause.message}"
    case other => other.toString

/** Why the node does not start with the peer snapshot it was given (`updateLedgerPeerSnapshot`,
  * `cardano-node/src/Cardano/Node/Run.hs` 705-760, at startup: the reference stops with each of
  * these). At a runtime reload only [[TooOld]] is refused; the others drop the snapshot
  * ([[SnapshotUse.Dropped]]).
  */
enum PeerSnapshotRefusal extends DomainError:
  /** A version 1 or 2 file: "Unsupported legacy peer snapshot version." */
  case LegacyVersion

  /** The snapshot is at the origin: "GenesisPoint is not a valid value in the peer snapshot file".
    */
  case AtOrigin

  /** The snapshot is of another network. */
  case WrongMagic(expected: Long, found: Long)

  /** The snapshot is older than `useLedgerAfterSlot` (`LedgerPeerSnapshotTooOld`). */
  case TooOld(after: BigInt, snapshot: BigInt)

  /** Genesis mode cannot make a safe ledger-peer set from an unreadable configured snapshot. */
  case UnreadableSnapshot(error: PeerSnapshotError)

  def message: String = this match
    case LegacyVersion => "the peer snapshot file is of a legacy version, which is not supported"
    case AtOrigin      => "the peer snapshot is at the origin, which is not a valid point"
    case WrongMagic(expected, found) =>
      s"the network magic $expected differs from the peer snapshot's $found"
    case TooOld(after, snapshot) =>
      s"the peer snapshot slot $snapshot is older than useLedgerAfterSlot $after: update the file"
    case UnreadableSnapshot(error) =>
      s"the Genesis peer snapshot could not be read: ${error.message}"

/** What the node does with the peer snapshot file of its topology. */
enum SnapshotUse:
  /** No file is named, or ledger peers are off (the reference ignores it, with a warning). */
  case Unused

  /** The file could not be read; as in the reference's Praos mode the node carries on without it
    * and says so.
    */
  case Ignored(error: PeerSnapshotError)

  case Loaded(file: LedgerPeerSnapshot[LedgerRelay])

  /** At a runtime reload, a file the reference refuses at start-up (unreadable in Genesis mode, of
    * a legacy version, at the origin, of another network): it goes on without a snapshot and says
    * nothing, its `NetworkConfigUpdateError` there being discarded (`Run.hs` 720-722, 734-736;
    * checked by running, 2026-11-17).
    */
  case Dropped(refusal: PeerSnapshotRefusal)

  def snapshot: Option[LedgerPeerSnapshot[LedgerRelay]] = this match
    case Loaded(file) => Some(file)
    case _            => None

/** When the reference reads the peer snapshot, its `isStartup` (`updateLedgerPeerSnapshot`,
  * `cardano-node/src/Cardano/Node/Run.hs` 713-722): at start-up and from the SIGHUP handler
  * installed before consensus has initialised (372-379, 423-430) a refusal stops what reads it;
  * from the handler installed once it has (605-612) the snapshot is dropped instead, but for one
  * older than `useLedgerAfterSlot`, which stops it in either.
  */
enum SnapshotPhase:
  case Startup, Runtime

/** The versions of the peer snapshot file a build's `FromJSON (LedgerPeerSnapshot BigLedgerPeers)`
  * reads. A version it does not read is a decode failure, which `updateLedgerPeerSnapshot` ignores
  * in Praos mode and is fatal at start-up in Genesis mode; a legacy version it reads is fatal in
  * either ([[PeerSnapshotRefusal.LegacyVersion]]).
  */
enum SnapshotFormats derives CanEqual:
  /** ouroboros-network c45735a5 (11.1), `Type.hs:254-299`: the version under `version` or
    * `NodeToClientVersion`, and 1, 2 and 23 read; cardano-node 11.1.3 then refuses 1 and 2 as
    * `"Unsupported legacy peer snapshot version."` (`cardano-node/src/Cardano/Node/Run.hs:745`).
    */
  case WithLegacy

  /** ouroboros-network 4646039f (11.2) and 2f1c154f (the Leios build), `Type.hs:230-251`: the
    * version under `NodeToClientVersion` only, and 23 only; a file of another version does not
    * decode (cardano-node 11.2.1 `cardano-node/src/Cardano/Node/Run.hs:767-772`, b9c1dbea
    * `:817-822`).
    */
  case V23Only

object SnapshotFormats:
  def of(build: ReferenceBuild): SnapshotFormats = build match
    case ReferenceBuild.Release11_1 => WithLegacy
    case ReferenceBuild.Release11_2 | ReferenceBuild.Leios | ReferenceBuild.Release12_0 => V23Only

/** The big ledger peer snapshot file named by `peerSnapshotFile` in the topology: the JSON
  * `FromJSON (LedgerPeerSnapshot BigLedgerPeers)` reads
  * (`Ouroboros.Network.PeerSelection.LedgerPeers.Type`, ouroboros-network 1.2.0.0,
  * `Type.hs:254-299`), with the relays of `FromJSON LedgerRelayAccessPoint`
  * (`RelayAccessPoint.hs:191-210`).
  *
  *   - The format is named by `version` (1, 2) or, in the newer files, `NodeToClientVersion` (23);
  *     which a build reads is [[SnapshotFormats]].
  *   - Versions 1 and 2 carry `slotNo` (a `SlotNo`, a `Word64`, or `"origin"`); version 23 carries
  *     `Point` (`"origin"` or `{"blockPointSlot", "blockPointHash"}`, the slot a `Word64`) and
  *     `NetworkMagic`, a `Word32`. Each is read through the `FromJSON` of its type
  *     ([[FromJson.word64]], [[FromJson.word]]), which reads a number in any notation, its exponent
  *     wrapping as aeson's machine `Int` does, and refuses a number written as a string; a refusal
  *     is [[PeerSnapshotError.Number]].
  *   - `bigLedgerPools` is a list of `{accumulatedStake, relativeStake, relays}`; the stakes are
  *     read as a `Rational` is ([[FromJson.ratio]], with the build's aeson): a JSON number, as the
  *     reference writes them (from a `Double`, `fromRational @Double`), is the exact decimal it is
  *     written as, and the object `{"numerator", "denominator"}` is read too.
  *   - A relay is `{"address", "port"}`. With a port that is an `Int` ([[FromJson.int]]), an
  *     address that is an IP address, as iproute's `readMaybe` reads one ([[ReadIp]]), is an
  *     address and any other is a domain, written with a trailing dot added; without a port, or
  *     with a port that `FromJSON Int` refuses (a string, a fraction, a number beyond 64 bits), it
  *     is an SRV domain, written with the dot added too. (The ledger's own relays do not get the
  *     dot: `PeerSelection.hs:50-57` of ouroboros-consensus.) A version 1 file's relays are read by
  *     `FromJSON LedgerRelayAccessPointV1` under 11.1 (c45735a5 `Type.hs:266-267`,
  *     `RelayAccessPoint.hs:286-305`), whose reading is the same as `FromJSON
  *     LedgerRelayAccessPoint`'s (`:191-210`), so the same reader reads both. A port outside 0 to
  *     65535, which the reference wraps into a `Word16` (`fromIntegral`), is refused here, as the
  *     standing rule on the reference's wraps has it (REF-2 (c)).
  */
object PeerSnapshot:
  type Result[A] = Either[PeerSnapshotError, A]

  def read(path: Path)(using ReferenceBuild): Result[LedgerPeerSnapshot[LedgerRelay]] =
    Either
      .catchNonFatal(Bytes.fromArray(Files.readAllBytes(path)))
      .leftMap(e => PeerSnapshotError.Unreadable(path.toString, e))
      .flatMap(decode)

  /** The snapshot the node uses, as `updateLedgerPeerSnapshot` decides it in `phase`: none unless
    * ledger peers are on and a file is named; in Praos mode a file that cannot be read is ignored;
    * one that cannot be read in Genesis mode, or reads but is of a legacy version, at the origin or
    * of another network, stops the node at start-up and is dropped at a runtime reload (`oops`,
    * 720-722); one older than `useLedgerAfterSlot` stops it in either (755).
    */
  def use(
      file: Option[Path],
      networkMagic: Long,
      ledger: UseLedgerPeers,
      consensusMode: ConsensusMode = ConsensusMode.PraosMode,
      phase: SnapshotPhase = SnapshotPhase.Startup
  )(using ReferenceBuild): Either[PeerSnapshotRefusal, SnapshotUse] =
    def oops(refusal: PeerSnapshotRefusal): Either[PeerSnapshotRefusal, SnapshotUse] = phase match
      case SnapshotPhase.Startup => Left(refusal)
      case SnapshotPhase.Runtime => Right(SnapshotUse.Dropped(refusal))
    (file, ledger) match
      case (Some(path), UseLedgerPeers.Use(after)) =>
        read(path) match
          case Left(error) if consensusMode == ConsensusMode.GenesisMode =>
            oops(PeerSnapshotRefusal.UnreadableSnapshot(error))
          case Left(error)                        => Right(SnapshotUse.Ignored(error))
          case Right(LedgerPeerSnapshot.V2(_, _)) => oops(PeerSnapshotRefusal.LegacyVersion)
          case Right(s @ LedgerPeerSnapshot.V23(point, magic, _)) =>
            point match
              case SnapshotPoint.Origin => oops(PeerSnapshotRefusal.AtOrigin)
              case SnapshotPoint.Block(slot, _) =>
                if magic != networkMagic then
                  oops(PeerSnapshotRefusal.WrongMagic(networkMagic, magic))
                else
                  after match
                    case AfterSlot.After(n) if slot < n =>
                      Left(PeerSnapshotRefusal.TooOld(n, slot))
                    case _ => Right(SnapshotUse.Loaded(s))
      case _ => Right(SnapshotUse.Unused)

  /** The file's bytes as `readPeerSnapshotFile` reads them, with aeson's `eitherDecodeStrict`
    * (`cardano-node/src/Cardano/Node/Configuration/TopologyP2P.hs:153-156` at cardano-node 11.1.3,
    * 11.2.4 and 2d43d1c5): aeson's grammar, the instance, then the check for input after the value.
    */
  def decode(bytes: Bytes)(using build: ReferenceBuild): Result[LedgerPeerSnapshot[LedgerRelay]] =
    AesonFile.decodeStrict(bytes) { json =>
      val root = json.hcursor
      val formats = SnapshotFormats.of(build)
      for
        version <- version(formats, root)
        snapshot <- (formats, version.toLong) match
          case (SnapshotFormats.WithLegacy, 1L | 2L) => v2(root)
          case (_, 23L)                              => v23(root)
          case _ => Left(PeerSnapshotError.UnsupportedVersion(version))
      yield snapshot
    }(PeerSnapshotError.NotJson(_))

  // ---------------------------------------------------------------------------------- fields

  /** The version, an `Int` (`parseBoundedIntegral`, [[FromJson.int]]): under 11.1
    * `v .: "version" <|> v .: "NodeToClientVersion"`, so a `version` that does not read as an `Int`
    * falls back to `NodeToClientVersion` and the refusal is the latter's; under the later builds
    * `NodeToClientVersion` only. A refusal of the last key tried keeps its typed cause
    * ([[PeerSnapshotError.Number]]).
    */
  private def version(formats: SnapshotFormats, root: ACursor): Result[BigInt] =
    def at(key: String): Result[BigInt] = root.downField(key).focus match
      case None    => Left(PeerSnapshotError.Missing(key))
      case Some(j) => FromJson.int(j).bimap(PeerSnapshotError.Number(key, _), BigInt(_))
    formats match
      case SnapshotFormats.WithLegacy => at("version").orElse(at("NodeToClientVersion"))
      case SnapshotFormats.V23Only    => at("NodeToClientVersion")

  private def required(c: ACursor, name: String): Result[Json] =
    c.downField(name).focus.toRight(PeerSnapshotError.Missing(name))

  /** A number of the type `read` reads, refused at `where` with its typed cause. */
  private def number[A](j: Json, where: String)(read: Json => Either[NumberError, A]): Result[A] =
    read(j).leftMap(PeerSnapshotError.Number(where, _))

  private def v2(root: ACursor)(using ReferenceBuild): Result[LedgerPeerSnapshot[LedgerRelay]] =
    for
      slot <- required(root, "slotNo").flatMap(slotOrOrigin(_, "slotNo"))
      pools <- pools(root)
    yield LedgerPeerSnapshot.V2(slot, pools)

  private def v23(root: ACursor)(using ReferenceBuild): Result[LedgerPeerSnapshot[LedgerRelay]] =
    for
      point <- required(root, "Point").flatMap(point)
      // `v .: "NetworkMagic"`, the `Word32` of `NetworkMagic` (`Type.hs:286` at c45735a5, `:236` at
      // 4646039f and 2f1c154f; `Ouroboros/Network/Magic.hs:16` at all three)
      magic <- required(root, "NetworkMagic").flatMap(number(_, "NetworkMagic")(FromJson.word(32)))
      pools <- pools(root)
    yield LedgerPeerSnapshot.V23(point, magic.toLong, pools)

  /** `WithOrigin SlotNo`: the string `"origin"` or, any other value, a `SlotNo`, a `Word64`
    * ([[FromJson.word64]]; `FromJSON (WithOrigin a)` and `SlotNo` 's derived `FromJSON`,
    * `cardano-slotting/src/Cardano/Slotting/Slot.hs:103-106` and `:44-47` at cardano-base c1e1ed8d
    * and 5813d211, `:86-89` and `:38-41` at 060819b5).
    */
  private def slotOrOrigin(j: Json, where: String): Result[WithOrigin[BigInt]] =
    if j.asString.contains("origin") then Right(WithOrigin.Origin)
    else number(j, where)(FromJson.word64).map(slot => WithOrigin.At(slot.toBigInt))

  private def point(j: Json): Result[SnapshotPoint] =
    if j.asString.contains("origin") then Right(SnapshotPoint.Origin)
    else
      val c = j.hcursor
      for
        slot <- required(c, "blockPointSlot")
          .flatMap(number(_, "Point.blockPointSlot")(FromJson.word64))
          .map(_.toBigInt)
        hashText <- required(c, "blockPointHash")
          .flatMap(_.asString.toRight(PeerSnapshotError.Malformed("Point.blockPointHash")))
        hash <- Bytes
          .fromHex(hashText)
          .leftMap(_ => PeerSnapshotError.Malformed("Point.blockPointHash"))
      yield SnapshotPoint.Block(slot, hash)

  private def pools(
      root: ACursor
  )(using ReferenceBuild): Result[Vector[SnapshotPool[LedgerRelay]]] =
    required(root, "bigLedgerPools")
      .flatMap(_.asArray.toRight(PeerSnapshotError.Malformed("bigLedgerPools")))
      .flatMap(_.zipWithIndex.traverse((j, i) => pool(j, i)))

  /** A stake, a `PoolStake` or `AccPoolStake`: a `Rational` newtype deriving its `FromJSON`
    * (`Type.hs:490-501`, ouroboros-network c45735a5; `:404-414` at 4646039f and 2f1c154f, the 11.2
    * and Leios builds), so aeson's `FromJSON (Ratio Integer)` ([[FromJson.ratio]]): a number with
    * an exponent within -1024 .. 1024 under every build, or the object
    * `{"numerator", "denominator"}`, whose components take the build's exponent bounds. A negative
    * stake, which the reference's instance reads, is refused here, as it was before: the stake maps
    * the snapshot feeds take a share as not negative (`LedgerPeerStake.sqrtThroughDouble`).
    */
  private def stake(c: ACursor, name: String, index: Int)(using ReferenceBuild): Result[Rational] =
    val where = s"bigLedgerPools[$index].$name"
    c.downField(name).focus match
      case None => Left(PeerSnapshotError.Missing(where))
      case Some(j) =>
        FromJson
          .ratio(j)
          .leftMap(PeerSnapshotError.Number(where, _))
          .filterOrElse(_ >= Rational.zero, PeerSnapshotError.Malformed(where))

  private def pool(j: Json, index: Int)(using ReferenceBuild): Result[SnapshotPool[LedgerRelay]] =
    val c = j.hcursor
    for
      accumulated <- stake(c, "accumulatedStake", index)
      relative <- stake(c, "relativeStake", index)
      listed <- required(c, "relays")
        .flatMap(_.asArray.toRight(PeerSnapshotError.Malformed(s"bigLedgerPools[$index].relays")))
      relays <- listed.zipWithIndex.traverse((r, k) =>
        relay(r, s"bigLedgerPools[$index].relays[$k]")
      )
      nonEmpty <- NonEmptyVector.fromVector(relays).toRight(PeerSnapshotError.NoRelays(index))
    yield SnapshotPool(AccPoolStake(accumulated), PoolStake(relative), nonEmpty)

  private def fullyQualified(name: String): String = if name.endsWith(".") then name else name + "."

  private def relay(j: Json, where: String): Result[LedgerRelay] =
    val c = j.hcursor
    for
      address <- required(c, "address")
        .flatMap(_.asString.toRight(PeerSnapshotError.Malformed(s"$where.address")))
      // `parseMaybe (o .: "port")` of an `Int` ([[FromJson.int]]): a port that is absent, or that
      // `FromJSON Int` refuses, is no port
      port = c.downField("port").focus.flatMap(FromJson.int(_).toOption)
      relay <- port match
        case None => Right(LedgerRelay.Srv(fullyQualified(address)))
        case Some(p) =>
          Option
            .when(p.isValidInt)(p.toInt)
            .flatMap(RelayPort.fromInt)
            .toRight(PeerSnapshotError.Malformed(s"$where.port"))
            .map { port =>
              ReadIp
                .readMaybe(address)
                .flatMap(ip => RelayIp.fromOctets(Bytes.fromArray(ip.toBytes))) match
                case Some(ip) => LedgerRelay.Address(ip, port)
                case None     => LedgerRelay.Domain(fullyQualified(address), port)
            }
    yield relay
