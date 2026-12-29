// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.cardanoconfig

import com.comcast.ip4s.{IpAddress, ipv4}
import java.nio.file.{Files, Path}
import munit.FunSuite
import scala.jdk.CollectionConverters.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.json.{JsonKey, JsonObject, JsonValue, NativeJson, Scientific}
import xyz.kd5ujc.scarab.network.DiffTime
import xyz.kd5ujc.scarab.node.RpcSettings
import xyz.kd5ujc.scarab.node.forge.PreparationLeadSlots.OneSlotBefore
import xyz.kd5ujc.scarab.protocol.Era

/** [[ResolveCases]] of the 11.2.4 release binary, which links cardano-config 2.2.3.0, over
  * `fixtures/reference/cardano-config-resolve`.
  */
class ResolveSuite
    extends ResolveCases(ConfigFormat.V2, "", refusedSections = 400, resolved = 100, adapted = 20)

/** [[ResolveCases]] of the 12.0.0 release binary, which links cardano-config 5.0.0.0, over
  * `fixtures/reference/cardano-config-resolve-12.0`.
  */
class Resolve12Suite
    extends ResolveCases(
      ConfigFormat.V5,
      "-12.0",
      refusedSections = 100,
      resolved = 60,
      adapted = 10
    )

/** Every case of `fixtures/reference/cardano-config-resolve` (`suffix` naming the release's): a
  * configuration file and a command line run through `cardano-node config resolve` of the release
  * binary whose reader writes `format`. Its documents are those of the release's
  * `cardano-config-migrate` (cardano-config's examples and cardano-node's configurations, by name),
  * the repository's files, and `all-sections` with one property changed.
  */
abstract class ResolveCases(
    format: ConfigFormat,
    suffix: String,
    refusedSections: Int,
    resolved: Int,
    adapted: Int
) extends FunSuite:
  private def parse(bytes: Array[Byte]): JsonValue =
    NativeJson.decodeStrict(Bytes.fromArray(bytes)).fold(e => fail(e.message), identity)

  private def jsonl(path: Path): List[JsonValue] =
    Files.readAllLines(path).asScala.toList.map(line => parse(line.getBytes("UTF-8")))

  private def field(value: JsonValue, name: String): Option[JsonValue] = value match
    case JsonValue.Object(fields) => fields.get(JsonKey.fromString(name))
    case _                        => None

  private def required(value: JsonValue, name: String): JsonValue =
    field(value, name).getOrElse(fail(s"no $name in $value"))

  private def text(value: JsonValue): String = value match
    case JsonValue.String(t) => t.asString
    case other               => fail(s"not a string: $other")

  private def lines(value: JsonValue): List[String] = value match
    case JsonValue.Array(items) => items.toList.map(text)
    case other                  => fail(s"not a list of lines: $other")

  private val cases = jsonl(
    Path.of("fixtures", "reference", s"cardano-config-resolve$suffix", "cases.jsonl")
  )

  private val documents: Map[String, JsonValue] =
    jsonl(
      Path.of("fixtures", "reference", s"cardano-config-migrate$suffix", "cases.jsonl")
    ).flatMap { c =>
      field(c, "input").map(text(required(c, "name")) -> _)
    }.toMap

  /** The document of a case: by the name it has in the migrate corpus, by the repository path, or
    * `all-sections` with its mutation.
    */
  private def document(c: JsonValue): JsonValue =
    val name = text(required(c, "name"))
    name.split('/').toList match
      case "repository" :: _ =>
        parse(
          Files.readAllBytes(
            Path.of(name.stripPrefix("repository/").split('/').dropRight(1).mkString("/"))
          )
        )
      case "override" :: base :: _ => documents(s"examples/$base")
      case "mutation" :: _ =>
        val m = required(c, "mutation")
        val (section, property) = (
          JsonKey.fromString(text(required(m, "section"))),
          JsonKey.fromString(text(required(m, "property")))
        )
        documents("examples/all-sections") match
          case JsonValue.Object(top) =>
            val JsonValue.Object(configuration) = top.get(Migrate.ConfigurationKey).get: @unchecked
            val sectionFields = configuration.get(section) match
              case Some(JsonValue.Object(s)) => s
              case _                         => JsonObject.empty
            val changed = configuration.updated(
              section,
              JsonValue.Object(sectionFields.updated(property, required(m, "value")))
            )
            JsonValue.Object(top.updated(Migrate.ConfigurationKey, JsonValue.Object(changed)))
          case other => fail(s"all-sections is not an object: $other")
      case ("edit" | "peel") :: _ =>
        val edits = field(c, "edits") match
          case Some(JsonValue.Array(es)) =>
            es.toList.map(e =>
              (
                required(e, "path") match
                  case JsonValue.Array(ks) => ks.toList.map(text)
                  case other               => fail(s"$name: a path that is not an array: $other")
                ,
                required(e, "value")
              )
            )
          case other => fail(s"$name: edits that are not an array: $other")
        edits.foldLeft(documents("examples/all-sections"))((doc, edit) =>
          setAt(doc, edit._1, edit._2)
        )
      case group :: base :: _ => documents(s"$group/$base")
      case _                  => fail(s"no document for $name")

  /** `document` with `value` at `path`, each object on the way made if absent (the recorder's
    * `apply_edits`).
    */
  private def setAt(document: JsonValue, path: List[String], value: JsonValue): JsonValue =
    path match
      case Nil => value
      case key :: rest =>
        val fields = document match
          case JsonValue.Object(o) => o
          case _                   => JsonObject.empty
        val k = JsonKey.fromString(key)
        JsonValue.Object(
          fields.updated(
            k,
            setAt(fields.get(k).getOrElse(JsonValue.Object(JsonObject.empty)), rest, value)
          )
        )

  /** A refusal before resolution: the reader's or a section's. */
  private enum Refusal:
    case Reader(error: ConfigFile.ConfigFileError)
    case InSection(failure: Sections.SectionFailure)
    case InTracing(failure: Envelope.TracingFailure)

    def message: String = this match
      case Reader(error)      => error.message
      case InSection(failure) => failure.message
      case InTracing(failure) => failure.message

  /** The reader's result: the user's configuration and its warnings, or the reader's refusal. */
  private def readFile(c: JsonValue): Either[Refusal, (JsonObject, Vector[ConfigWarning])] =
    ConfigFile.read(format, Some(s"/w/${text(required(c, "config"))}"), document(c)) match
      case Left(error) => Left(Refusal.Reader(error))
      case Right((envelope, warnings)) =>
        envelope.configuration match
          case JsonValue.Object(configuration) => Right((configuration, warnings))
          case other => fail(s"a configuration that is not an object: $other")

  /** The sections of the document as the reader reads them, or the reader's or a section's refusal.
    */
  private def readSections(c: JsonValue): Either[Refusal, Sections.FromFile] =
    readFile(c).flatMap((configuration, _) =>
      for
        sections <- Sections.read(format, configuration).left.map(Refusal.InSection(_))
        _ <- Sections.tracing
          .decode(JsonValue.Object(configuration))
          .left
          .map(f => Refusal.InTracing(Envelope.TracingFailure(f)))
      yield sections
    )

  /** The case's command line, as cardano-config's `parseCliArgs` reads the flags the corpus uses.
    */
  private def commandLine(args: List[String]): Resolve.CommandLine =
    val flags = args
      .sliding(2)
      .collect { case flag :: value :: Nil if flag.startsWith("--") => flag -> value }
      .toMap
    def has(flag: String) = args.contains(flag)
    val database = (
      flags.get("--database-path"),
      flags.get("--immutable-database-path"),
      flags.get("--volatile-database-path")
    ) match
      case (Some(path), _, _)           => Some(Sections.DatabasePaths.Single(path))
      case (None, Some(imm), Some(vol)) => Some(Sections.DatabasePaths.Split(imm, vol))
      case _                            => None
    val address: IpAddress =
      flags
        .get("--grpc-listen-address")
        .map(a => IpAddress.fromString(a).getOrElse(fail(a)))
        .getOrElse(ipv4"127.0.0.1")
    val endpoint = flags.get("--grpc-socket-path") match
      case Some(path) => Some(Sections.GrpcEndpoint.UnixSocket(path))
      case None =>
        flags.get("--grpc-listen-port").map(p => Sections.GrpcEndpoint.Http(address, p.toInt))
    Resolve.CommandLine(
      database,
      flags.get("--socket-path"),
      Resolve.Credentials.empty.copy(
        shelleyKes = flags.get("--shelley-kes-key").map(Resolve.KesSource.KeyFile(_)),
        shelleyVrfKey = flags.get("--shelley-vrf-key"),
        shelleyOperationalCertificate = flags.get("--shelley-operational-certificate")
      ),
      Option.when(has("--start-as-non-producing-node"))(true),
      Option.when(has("--grpc-enable"))(true),
      endpoint
    )

  private def some[A](a: A): Option[A] = Some(a)

  /** `Render`'s weakening of the resolved sections to the form a file writes. */
  private def weakened(r: Resolve.Resolved): Sections.FromFile =
    import Sections.*
    val n = r.network
    val t = n.syncTargets
    FromFile(
      Storage[Partial](some(r.storage.databasePath), some(r.storage.ledgerDb)),
      Consensus[Partial](some(r.consensus.mode), r.consensus.preparedForging),
      r.protocol.copy[Partial](startAsNonProducingNode = some(r.protocol.startAsNonProducingNode)),
      Network[Partial](
        some(n.diffusionMode),
        some(n.maxConcurrencyBulkSync),
        some(n.maxConcurrencyDeadline),
        some(n.protocolIdleTimeout),
        some(n.timeWaitTimeout),
        some(n.egressPollInterval),
        some(n.chainSyncIdleTimeout),
        AcceptedConnectionsLimit[Partial](
          some(n.acceptedConnectionsLimit.hard),
          some(n.acceptedConnectionsLimit.soft),
          some(n.acceptedConnectionsLimit.delay)
        ),
        n.deadlineTargets,
        PeerTargets[Partial](
          some(t.root),
          some(t.known),
          some(t.established),
          some(t.active),
          some(t.knownBigLedger),
          some(t.establishedBigLedger),
          some(t.activeBigLedger)
        ),
        some(n.minBigLedgerPeersForTrustedState),
        n.peerSharing,
        some(n.responderCoreAffinityPolicy),
        some(n.experimentalProtocolsEnabled),
        some(n.txSubmissionLogic),
        some(n.txSubmissionInitDelay)
      ),
      LocalConnections[Partial](
        r.localConnections.socketPath,
        some(r.localConnections.enableGrpc),
        r.localConnections.grpcEndpoint
      ),
      Mempool[Partial](
        r.mempool.capacityOverride,
        some(r.mempool.timeoutSoft),
        some(r.mempool.timeoutHard),
        some(r.mempool.timeoutCapacity)
      ),
      r.testing
        .copy[Partial](experimentalHardForksEnabled = some(r.testing.experimentalHardForksEnabled)),
      r.added.map(a => Added[Partial](Peras[Partial](some(a.peras.enabled)), a.leios))
    )

  private def added(sections: Sections.FromFile): Sections.Added[Sections.Partial] =
    sections.added.getOrElse(fail("no Peras or Leios section"))

  /** How a section of ours differs from the release's resolved one, read back with the section's
    * own codec, if it does.
    */
  private def sectionDiffers(
      section: Section,
      ours: Sections.FromFile,
      release: JsonObject
  ): Option[String] =
    def against[A](mine: A, codec: Codec[A]): Option[String] =
      val theirs = Sections
        .parse(release, section, codec)
        .fold(f => fail(s"the release's ${section.name}: ${f.message}"), identity)
      Option.when(mine != theirs)(s"${section.name}:\n    ours $mine\n    release $theirs")
    section match
      case Section.Storage          => against(ours.storage, Sections.storage)
      case Section.Consensus        => against(ours.consensus, Sections.consensus(format))
      case Section.Protocol         => against(ours.protocol, Sections.protocol(format))
      case Section.Network          => against(ours.network, Sections.network(format))
      case Section.LocalConnections => against(ours.localConnections, Sections.localConnections)
      case Section.Mempool          => against(ours.mempool, Sections.mempool)
      case Section.Testing          => against(ours.testing, Sections.testing(format))
      case Section.Peras            => against(added(ours).peras, Sections.peras)
      case Section.Leios            => against(added(ours).leios, Sections.leios)

  // A refusal after the sections are read: of resolution; about a file the configuration names (a
  // genesis file, which the error names in place of the main configuration file, or a genesis file's
  // injection, at its key); of the node's own parser, which `config resolve` runs on a legacy file
  // after cardano-config's; or of the command line.
  private def refusedLater(stderr: List[String]): Boolean =
    stderr.headOption.exists(header =>
      header.startsWith("The configuration is inconsistent") ||
        header.startsWith("AesonException ") ||
        header.startsWith("Missing: ") ||
        // trace-dispatcher's reading of the tracing options, which the node does not port (#222)
        header.startsWith("YAML exception:") ||
        header.startsWith("Aeson exception:") ||
        (header.startsWith("Error parsing the cardano-node configuration (section ") &&
          (!header.endsWith(" in the main configuration file:") ||
            stderr.lift(1).exists(_.startsWith("  Error in $.ShelleyGenesisFile: extraConfig."))))
    )

  // A refusal's lines, whole: the release's stderr as recorded, line for line, trailing empty lines
  // included
  private def whole(lines: List[String]): List[String] = lines

  test("sections: every document is read, or refused, as config resolve reads or refuses it") {
    val verdicts = cases.map { c =>
      val name = text(required(c, "name"))
      val stderr = lines(required(c, "stderr")).filterNot(_.startsWith("Warning: "))
      readSections(c) match
        case Left(refusal) =>
          val ours = whole(refusal.message.split("\n", -1).toList)
          Either.cond(
            ours == whole(stderr),
            true,
            s"$name:\n  ours: ${ours.mkString(" | ")}\n  release: ${whole(stderr).mkString(" | ")}"
          )
        case Right(_) =>
          val ok = field(c, "resolved").exists(_ != JsonValue.Null) || refusedLater(stderr)
          Either.cond(
            ok,
            false,
            s"$name: read here, refused by the release: ${stderr.take(3).mkString(" | ")}"
          )
    }
    val differing = verdicts.collect { case Left(d) => d }
    assert(differing.isEmpty, s"${differing.size} differ:\n${differing.take(25).mkString("\n")}")
    assert(verdicts.count(_ == Right(true)) >= refusedSections, verdicts.count(_ == Right(true)))
  }

  test(
    "resolution: every configuration the release resolved resolves to the same sections and warnings; every one it found inconsistent, with the same violations"
  ) {
    val verdicts = cases.flatMap { c =>
      val name = text(required(c, "name"))
      val stderr = lines(required(c, "stderr"))
      val released = field(c, "resolved").collect { case JsonValue.Object(o) => o }
      val inconsistent = stderr
        .dropWhile(_.startsWith("Warning: "))
        .headOption
        .contains("The configuration is inconsistent:")
      readFile(c).toOption
        .filter(_ => readSections(c).isRight)
        .flatMap { (configuration, readerWarnings) =>
          val ours = Resolve.resolve(
            format,
            commandLine(lines(required(c, "args"))),
            JsonValue.Object(configuration)
          )
          (released, ours) match
            case (Some(theirs), Right((resolved, warnings))) =>
              val kept =
                field(c, "kept").map(text).flatMap(k => Section.of(format).find(_.name == k))
              val sections = kept.fold(Section.of(format))(List(_))
              val differing = sections.flatMap(sectionDiffers(_, weakened(resolved), theirs))
              val warned = (readerWarnings ++ warnings).map(w => s"Warning: ${w.message}").toList
              Some(
                Either.cond(
                  differing.isEmpty && warned == stderr.filter(_.startsWith("Warning: ")),
                  true,
                  s"$name: ${differing.mkString("; ")}" +
                    s" warnings ours ${warned} release ${stderr.filter(_.startsWith("Warning: "))}"
                )
              )
            case (None, Left(error)) if inconsistent =>
              val ourLines = whole(error.message.split("\n", -1).toList)
              val theirs = whole(stderr.dropWhile(_.startsWith("Warning: ")))
              Some(
                Either.cond(
                  ourLines == theirs,
                  true,
                  s"$name:\n  ours ${ourLines}\n  release ${theirs}"
                )
              )
            case (None, _) if inconsistent =>
              Some(Left(s"$name: resolved here, inconsistent for the release"))
            case (Some(_), Left(error)) =>
              Some(Left(s"$name: refused here (${error.message}), resolved by the release"))
            case (None, _) => None
        }
    }
    val differing = verdicts.collect { case Left(d) => d }
    assert(differing.isEmpty, s"${differing.size} differ:\n${differing.take(15).mkString("\n")}")
    assert(verdicts.size >= resolved, verdicts.size)
  }

  /** The section the format names the Dijkstra genesis in. */
  private val dijkstraSection: String = format match
    case ConfigFormat.V2 => "Testing"
    case ConfigFormat.V5 => "Protocol"

  /** A scalar of the release's resolved configuration, as the adapter test compares it. */
  private def scalar(value: JsonValue): String = value match
    case JsonValue.String(_) => text(value)
    case JsonValue.Bool(b)   => b.toString
    case JsonValue.Number(n) =>
      (BigDecimal(n.coefficient) * BigDecimal(10).pow(n.base10Exponent.toInt)).bigDecimal
        .stripTrailingZeros()
        .toPlainString
    case other => fail(s"not a scalar: $other")

  private def at(o: JsonObject, section: String, key: String): Option[String] =
    o.get(JsonKey.fromString(section))
      .flatMap(field(_, key))
      .filterNot(_ == JsonValue.Null)
      .map(scalar)

  test(
    "adapter: every configuration the release resolved adapts to the node's, with the release's genesis files, hashes, socket, magic, capacity, hard forks and gRPC; a split database is refused"
  ) {
    val eras = List(
      Era.Shelley -> "Shelley",
      Era.Allegra -> "Allegra",
      Era.Mary -> "Mary",
      Era.Alonzo -> "Alonzo",
      Era.Babbage -> "Babbage",
      Era.Conway -> "Conway"
    )
    val verdicts = cases.flatMap { c =>
      val name = text(required(c, "name"))
      val released = field(c, "resolved").collect { case JsonValue.Object(o) => o }
      (released, field(c, "kept")) match
        case (Some(theirs), None) =>
          readFile(c).toOption
            .filter(_ => readSections(c).isRight)
            .flatMap((configuration, _) =>
              Resolve
                .resolve(
                  format,
                  commandLine(lines(required(c, "args"))),
                  JsonValue.Object(configuration)
                )
                .toOption
            )
            .map { (resolved, _) =>
              val split = theirs
                .get(JsonKey.fromString("Storage"))
                .flatMap(field(_, "DatabasePath"))
                .exists { case JsonValue.Object(_) => true; case _ => false }
              (Adapter.nodeConfig(resolved, format.build), split) match
                case (Left(Adapter.AdapterError.SplitDatabase(_, _)), true) => Right(false)
                case (Right(config), false) =>
                  val settings = config.settings
                  val pairs = List(
                    "ByronGenesisFile" -> Some(config.files.byron),
                    "ShelleyGenesisFile" -> Some(config.files.shelley),
                    "AlonzoGenesisFile" -> Some(config.files.alonzo),
                    "ConwayGenesisFile" -> Some(config.files.conway),
                    "CheckpointsFile" -> config.files.checkpoints,
                    "ByronGenesisHash" -> config.hashes.byron.map(_.hex),
                    "ShelleyGenesisHash" -> config.hashes.shelley.map(_.hex),
                    "AlonzoGenesisHash" -> config.hashes.alonzo.map(_.hex),
                    "ConwayGenesisHash" -> config.hashes.conway.map(_.hex),
                    "CheckpointsFileHash" -> config.hashes.checkpoints.map(_.hex),
                    "StartAsNonProducingNode" -> settings.startAsNonProducingNode.map(_.toString)
                  ).map((key, ours) => (s"Protocol.$key", ours, at(theirs, "Protocol", key))) ++
                    List(
                      (
                        "Protocol.RequiresNetworkMagic",
                        config.requiresNetworkMagic
                          .map(m => if m then "RequiresMagic" else "RequiresNoMagic"),
                        at(theirs, "Protocol", "RequiresNetworkMagic")
                          .orElse(Some("RequiresNoMagic"))
                      ),
                      (
                        s"$dijkstraSection.DijkstraGenesisFile",
                        config.files.dijkstra,
                        at(theirs, dijkstraSection, "DijkstraGenesisFile")
                      ),
                      (
                        s"$dijkstraSection.DijkstraGenesisHash",
                        config.hashes.dijkstra.map(_.hex),
                        at(theirs, dijkstraSection, "DijkstraGenesisHash")
                      ),
                      (
                        "Consensus.PreparedForging",
                        Some((settings.leios.preparedForging == OneSlotBefore).toString),
                        // format 2 has no such setting, and the node's default is on
                        at(theirs, "Consensus", "PreparedForging").orElse(Some("true"))
                      ),
                      (
                        "Testing.ExperimentalHardForksEnabled",
                        Some(settings.experimentalHardForksEnabled.toString),
                        at(theirs, "Testing", "ExperimentalHardForksEnabled")
                      ),
                      (
                        "LocalConnections.SocketPath",
                        settings.socketPath,
                        at(theirs, "LocalConnections", "SocketPath")
                      ),
                      (
                        "LocalConnections.EnableGrpc",
                        Some((settings.rpc == RpcSettings.Enabled).toString),
                        at(theirs, "LocalConnections", "EnableGrpc")
                      ),
                      (
                        "Mempool.CapacityBytesOverride",
                        settings.mempoolCapacityBytes.map(_.toLong.toString),
                        // `ByteSize32 . fromIntegral`: the low 32 bits
                        at(theirs, "Mempool", "CapacityBytesOverride")
                          .map(n => (BigInt(n) & BigInt(0xffffffffL)).toString)
                      )
                    ) ++ eras.map((era, label) =>
                      (
                        s"Testing.Test${label}HardForkAtEpoch",
                        config.hardForkEpochs.get(era).map(_.toString),
                        at(theirs, "Testing", s"Test${label}HardForkAtEpoch")
                      )
                    )
                  val differing = pairs.collect {
                    case (key, ours, release) if ours != release =>
                      s"$key ours $ours release $release"
                  }
                  Either.cond(differing.isEmpty, true, s"$name: ${differing.mkString("; ")}")
                case (other, _) => Left(s"$name: split $split, adapted $other")
            }
        case _ => None
    }
    val differing = verdicts.collect { case Left(d) => d }
    assert(differing.isEmpty, s"${differing.size} differ:\n${differing.take(15).mkString("\n")}")
    // both ways: the examples' own split database, and the configurations the node takes
    assert(verdicts.count(_ == Right(true)) >= adapted, verdicts.count(_ == Right(true)))
    assert(verdicts.count(_ == Right(false)) >= adapted, verdicts.count(_ == Right(false)))
  }

  test("role defaults: each is the Configuration object of cardano-config's defaults file") {
    List(Role.BlockProducer -> "config.blockproducer.json", Role.Relay -> "config.relay.json")
      .foreach { (role, file) =>
        val shipped = parse(
          Files.readAllBytes(
            Path.of("fixtures", "reference", s"cardano-config-defaults$suffix", file)
          )
        )
        assertEquals(RoleDefaults.of(format, role), required(shipped, "Configuration"), file)
      }
  }

  test(
    "adapter: a duration floors to a picosecond, however small, and one whose power of ten the JVM cannot hold is refused"
  ) {
    assertEquals(
      Adapter.diffTime(Scientific(15, -1)),
      Right(DiffTime.picoseconds(BigInt(1500000000000L)))
    )
    assertEquals(Adapter.diffTime(Scientific(1, -13)), Right(DiffTime.picoseconds(BigInt(0))))
    assertEquals(Adapter.diffTime(Scientific(-1, -13)), Right(DiffTime.picoseconds(BigInt(-1))))
    // below a picosecond by two billion orders of magnitude, without a power of ten that size
    assertEquals(
      Adapter.diffTime(Scientific(7, -2000000000L)),
      Right(DiffTime.picoseconds(BigInt(0)))
    )
    assertEquals(
      Adapter.diffTime(Scientific(-7, -2000000000L)),
      Right(DiffTime.picoseconds(BigInt(-1)))
    )
    // zero is zero, whatever its exponent
    assertEquals(
      Adapter.diffTime(Scientific(0, 1000000000L)),
      Right(DiffTime.picoseconds(BigInt(0)))
    )
    // past an Int's power, and past the JVM's largest integer, about 10^646456992
    List(Scientific(1, Long.MaxValue), Scientific(1, 1L << 40), Scientific(1, 1000000000L))
      .foreach(seconds =>
        assertEquals(
          Adapter.diffTime(seconds),
          Left(Adapter.AdapterError.DurationOutOfRange(seconds)),
          seconds
        )
      )
  }
