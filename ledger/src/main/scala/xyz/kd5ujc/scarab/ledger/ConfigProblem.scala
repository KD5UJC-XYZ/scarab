// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.{DomainError, WordedError}
import io.circe.{DecodingFailure, ParsingFailure}
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.vrf.PraosLeaderThreshold as Leader
import xyz.kd5ujc.scarab.protocol.Era

/** Configuration failures retain parsed inputs and source causes; text is rendered at presentation.
  */
enum ConfigProblem:
  case ActiveSlotsCoefficient(cause: Leader.Error)
  case FileMissing(role: String, file: String)
  case GenesisHashMismatch(role: String, file: String, expected: String, actual: String)
  case RemovedFlag(flag: String)
  case JsonSyntax(context: String, cause: ParsingFailure)

  /** A file the reference reads with aeson's `eitherDecodeStrict` or `eitherDecode` that it refuses
    * before any typed decoder, or for input after its value ([[json.AesonFile]]).
    */
  case AesonSyntax(context: String, cause: json.NativeJson.DecodeError)

  /** A file the reference reads with `parseCanonicalJSON` that it refuses (#730). */
  case CanonicalJsonSyntax(context: String, cause: json.CanonicalJson.ParseError)

  case JsonField(context: String, field: String, cause: DecodingFailure)
  case MissingField(context: String, field: String)
  case InvalidTimestamp(value: String, cause: Throwable)
  case FractionalSlotMilliseconds(value: json.Scientific)

  /** A slot length whose milliseconds a signed 64-bit integer does not hold: Scarab keeps the slot
    * length in whole milliseconds, not the reference's `Micro` (a difference kept, listed in
    * `docs/compatibility/native-genesis-start.md`).
    */
  case SlotMillisecondsOutOfRange(value: json.Scientific)
  case ByronGenesisRequired
  case IntegerText(context: String, value: String)
  case Base64(context: String, value: String, cause: Throwable)
  case Base58Address(value: String)

  /** A Byron genesis non-AVVM balance whose key is Base58 but not a Byron address as
    * `decodeAddressBase58` reads it (#728).
    */
  case ByronGenesisAddress(value: String, cause: LedgerDecodeError)

  /** A field of the Byron genesis that `FromJSON GenesisData` refuses (#734). */
  case ByronGenesisValue(field: ByronGenesisField, cause: ByronFieldError)

  /** A Byron genesis AVVM balance whose key `fromAvvmVK` refuses (#729). */
  case AvvmKey(value: String, cause: AvvmKeyError)
  case Hex(cause: Bytes.HexError)
  case ByteLength(context: String, expected: Int, actual: Int)
  case LedgerValue(cause: LedgerDecodeError)
  case GenesisAddressEncoding(cause: xyz.kd5ujc.scarab.codec.Cbor.Error)

  /** A crypto provider failed while the configuration was checked (a Byron genesis delegation
    * certificate): there is no verdict on the genesis, which is not a fault of the genesis.
    */
  case GenesisUnverifiable(cause: ProviderDefect)
  case GenesisPool(cause: GenesisPoolFields.Error)
  case Credential(value: String)
  case DRep(value: String)
  case GenesisCostModel(cause: CostModelProblem)
  case NonPositive(context: String, value: BigDecimal)

  /** The Shelley genesis's `slotsPerKESPeriod` is 0, which the reference reads: it starts, and
    * fails when a header or its forger first needs a KES period (an approved deviation, #1480).
    */
  case SlotsPerKesPeriodZero
  case Negative(context: String, value: BigDecimal)

  /** A genesis number the reference's `FromJSON` instance refuses. */
  case GenesisNumber(field: GenesisNumberField, cause: json.NumberError)

  /** A configuration number the reference's `FromJSON` instance refuses. */
  case ConfigNumber(field: ConfigNumberField, cause: json.NumberError)

  /** A field of a genesis file that the reference's parser refuses ([[GenesisSchema]]). */
  case GenesisField(file: GenesisFile, path: Vector[String], cause: GenesisFieldError)

  /** A security parameter the chain store cannot count in an `Int`, though the reference's
    * `NonZero Word64` holds it. An approved deviation, recorded in #474.
    */
  case SecurityParamBeyondStorage(k: BigInt)

  /** A Byron security parameter of zero. The reference makes it a `NonZero` with `error`, so the
    * release node stops at its start (`fromByronBlockCount`, ouroboros-consensus 82ecba32,
    * `Byron/Ledger/Conversions.hs:44-45`); the node's setup refuses it instead.
    */
  case SecurityParamZero

  case ExpectedObject(context: String, actual: io.circe.Json)

  /** The configuration is a cardano-config envelope (`$schema`, `Version`, `MinNodeVersion` and
    * every setting nested under `Configuration`), which the reference tells from the flat dialect
    * by its top-level `Configuration` key (`classifyConfigurationFile`) and reads with
    * cardano-config alone. The node resolves one given with `--config` under the 11.2 build; the
    * Leios build's cardano-config it does not read yet (#1002), nor an envelope in a genesis
    * directory, so there it refuses the file rather than read its top level as a configuration with
    * every key absent.
    */
  case CardanoConfigEnvelope
  case Selection(context: String, value: String, allowed: Set[String])
  case ConflictingFields(fields: Set[String])
  case RenamedField(previous: String, current: String)

  /** `MempoolCapacityBytesOverride` is neither a `Word32` number of bytes nor `NoOverride`, as
    * cardano-node 11.1.3 reads it (`cardano-node/src/Cardano/Node/Configuration/POM.hs:475-487`).
    */
  case MempoolCapacity(actual: io.circe.Json)

  /** Some of `MempoolTimeoutSoft`, `MempoolTimeoutHard` and `MempoolTimeoutCapacity` are set and
    * not all, `set` those that are: cardano-node refuses the configuration with the text this case
    * renders (cardano-node 11.1.3, `cardano-node/src/Cardano/Node/Configuration/POM.hs:889-897`).
    */
  case MempoolTimeouts(set: Set[String])
  case PeerTargets[E <: DomainError](cause: E)

  /** The outbound limit (`MaxOutboundConnections`, `--max-outbound`) is below the counted dials the
    * governor uses at once: its largest established target and its largest established target of
    * big ledger peers (local roots are left out of the limit). The limit would refuse the
    * governor's own dials, so the node refuses it.
    */
  case OutboundLimitBelowTargets(limit: Int, established: Int, establishedBig: Int)
  case PeerAddress[E <: DomainError](cause: E)

  /** `--listen` names an address the node cannot listen on: a name that does not resolve, or an
    * IPv6 address, which is refused until `IPV6_V6ONLY` can be set (issues 854 and 859).
    */
  case ListenAddress(address: String, cause: xyz.kd5ujc.scarab.protocol.TcpSocketError[?, ?])
  case PeerSnapshot[E <: DomainError](cause: E)
  case StateMirror[E <: DomainError](cause: E)
  case GenesisStart(cause: rules.GenesisStartError)

  /** A problem of another module's own family, which this one shows in that family's words. */
  case Ancillary[E <: WordedError](cause: E)
  case FileRead(file: String, cause: Throwable)

  /** A tracing configuration file that names another (`HermodTracing`) more than four times over,
    * which trace-dispatcher stops at (`readConfigurationInt`, trace-dispatcher 2.13.4
    * `src/Cardano/Logging/ConfigurationParser.hs` 204-232).
    */
  case TracingRedirects(file: String)
  case InvalidPath(value: String, cause: Throwable)
  case MissingGenesis
  case MissingGenesisParameters
  case MissingChunkSize
  case TopologyPort(actual: io.circe.Json)
  case UnspecifiedDestination(value: String)
  case SrvAccessPoint(value: String)
  case UntrustedBootstrap
  case MissingValency

  /** A number of the topology that the `FromJSON` instance of its type refuses. */
  case TopologyNumber(field: TopologyNumberField, cause: json.NumberError)
  case UnknownFlag(flag: String)
  case DuplicateFlag(flag: String)
  case MissingFlagValue(flag: String)
  case UnexpectedArgument(value: String)
  case MissingFlag(flag: String)
  case RequiredOneOf(flags: Set[String])

  /** `flag` was given with `others`, which it excludes: `--network` names the official files that
    * `--config`, `--topology` and `--genesis-dir` would name (#1635).
    */
  case ExclusiveFlags(flag: String, others: Set[String])

  /** The node's classes give no location to read the files built in beside them from (`--network`,
    * #1635): a class loader that names no code source, or one with no location.
    */
  case BuiltInFilesUnlocated
  case FlagValue(flag: String, value: String)
  case FlagDependency(flags: Set[String], required: String)
  case LogSink(value: String)
  case LogNamespace(value: String)
  case Usage(command: String)
  case WithUsage(cause: ConfigProblem, usage: String)
  case AncillaryVerificationRequired
  case AncillaryKeyRequired

  /** A `--reference-build` value that names no build this build knows. */
  case ReferenceBuildUnknown(cause: xyz.kd5ujc.scarab.protocol.UnknownReferenceBuild)

  /** A `--reference-build` value that names a build whose rules are not followed yet (#1979). */
  case ReferenceBuildNotYet(cause: xyz.kd5ujc.scarab.protocol.ReferenceBuildNotYet)

  /** `follow` under a build whose certifying ranking blocks are applied from its endorser-block
    * store, with no store to open (#54): this build has the on-disk store only, so chain selection
    * would park a certifying block for a closure nothing can acquire.
    */
  case LeiosStoreRequired(build: xyz.kd5ujc.scarab.protocol.ReferenceBuild)

  /** A `--plutus-vm` value that names no Plutus evaluator this build knows (#43). */
  case PlutusVmUnknown(cause: xyz.kd5ujc.scarab.plutus.UnknownPlutusVm)

  /** The JVM, `name` of `version`, is known to run without the options that keep it from
    * miscompiling the node's code (issue 1521).
    */
  case JitWorkaroundMissing(name: String, version: String, options: List[String])

  /** `--forge` combined with `--plutus-vm scalus`, refused whatever gates the Scalus artifact
    * passes: block production with Scalus waits for the full Scalus mode, in which Scalus's ledger
    * rules and VM run together (ADR 0027, amendment of 2026-12-25).
    */
  case PlutusVmForgingUnsupported(vm: xyz.kd5ujc.scarab.plutus.PlutusVm)

  /** `--plutus-vm scalus` requested for a reference build whose Plutus release the resolved Scalus
    * artifact does not support (ADR 0027, amendment of 2026-12-14).
    */
  case PlutusVmBuildUnsupported(
      vm: xyz.kd5ujc.scarab.plutus.PlutusVm,
      build: xyz.kd5ujc.scarab.protocol.ReferenceBuild,
      release: xyz.kd5ujc.scarab.uplc.PlutusRelease
  )

  /** A database previously opened with evaluation-only `--plutus-vm scalus` cannot be reopened by
    * `--plutus-vm scarab` (follower or forger), so a production/forging run never inherits ledger
    * state accepted under a different evaluator (ADR 0027, amendment of 2026-12-14).
    */
  case PlutusVmDatabaseMismatch(
      database: java.nio.file.Path,
      recorded: xyz.kd5ujc.scarab.plutus.PlutusVm,
      requested: xyz.kd5ujc.scarab.plutus.PlutusVm
  )

  def message: String = this match
    case ActiveSlotsCoefficient(e)    => e.message
    case GenesisNumber(field, cause)  => s"genesis ${field.key}: ${cause.message}"
    case TopologyNumber(field, cause) => s"topology ${field.key}: ${cause.message}"
    case ConfigNumber(field, cause)   => s"configuration ${field.key}: ${cause.message}"
    case GenesisField(file, path, cause) =>
      s"${file.label} genesis ${path.mkString(".")}: ${cause.message}"
    case SecurityParamBeyondStorage(k) =>
      s"genesis securityParam $k: the chain store counts at most ${Int.MaxValue} blocks"
    case SecurityParamZero => "Byron genesis protocolConsts.k 0: the security parameter is not zero"
    case SlotsPerKesPeriodZero =>
      "Shelley genesis slotsPerKESPeriod 0: a KES period lasts at least one slot"
    case JsonSyntax(context, cause)  => s"$context is not JSON: ${cause.message}"
    case AesonSyntax(context, cause) => s"$context is not JSON: ${cause.message}"
    case CardanoConfigEnvelope =>
      "configuration: a cardano-config envelope (a top-level Configuration key), a dialect this " +
        "node reads only from --config under the 11.2 reference build; give it the flat " +
        "configuration, with every key at the top level"
    case CanonicalJsonSyntax(context, cause) =>
      s"$context is not canonical JSON: unexpected input at byte ${cause.offset}"
    case JsonField(context, field, cause) => s"$context $field: ${json.JsonPreview.failure(cause)}"
    case ExpectedObject(context, actual) =>
      s"$context: expected an object, got ${json.JsonPreview.of(actual)}"
    case MissingField(context, field) => s"$context: missing required field $field"
    case FileMissing(role, file)      => s"missing $role file $file"
    case FileRead(file, cause)        => s"cannot read $file: ${cause.getMessage}"
    case TracingRedirects(_)          => "hermod.readConfigurationInt: too many redirects"
    case InvalidPath(value, cause: java.nio.file.InvalidPathException) =>
      s"cannot name the file $value: ${cause.getReason}"
    case InvalidPath(value, cause) => s"cannot name the file $value: ${cause.getMessage}"
    case UnknownFlag(flag)         => s"unknown flag $flag"
    case DuplicateFlag(flag)       => s"duplicate flag $flag"
    case MissingFlagValue(flag)    => s"flag $flag needs a value"
    case UnexpectedArgument(value) => s"unexpected argument $value"
    case MissingFlag(flag)         => s"$flag is required"
    case RemovedFlag(flag)         => s"--$flag was removed"
    case FlagValue(flag, value)    => s"--${flag.stripPrefix("--")}: cannot use $value"
    case FlagDependency(flags, required) =>
      s"${flags.toVector.sorted.mkString(", ")} need --$required"
    case ExclusiveFlags(flag, others) =>
      s"$flag cannot be given with ${others.toVector.sorted.mkString(", ")}"
    case BuiltInFilesUnlocated =>
      "the node's classes name no location to read the built-in configuration files from"
    case LogSink(value)      => s"no sink $value (stdout, stderr, file)"
    case LogNamespace(value) => s"no namespace $value"
    case ConflictingFields(fields) =>
      s"specify one of ${fields.toVector.sorted.mkString(", ")}, not both"
    case GenesisUnverifiable(cause) => s"no verdict on the genesis: ${cause.message}"
    case GenesisCostModel(cause)    => s"genesis cost models: ${cause.message}"
    case ByronGenesisAddress(value, cause) =>
      s"byron genesis nonAvvmBalances: $value is not a Byron address: ${cause.message}"
    case ByronGenesisValue(ByronGenesisField.Top, cause) => s"byron genesis: ${cause.message}"
    case ByronGenesisValue(field, cause) => s"byron genesis ${field.key}: ${cause.message}"
    case AvvmKey(value, AvvmKeyError.Format) =>
      s"byron genesis avvmDistr: $value is not base64(url)"
    case AvvmKey(value, AvvmKeyError.Length(n)) =>
      s"byron genesis avvmDistr: $value is $n bytes, a redeem key is 32"
    case ReferenceBuildUnknown(cause) => s"--reference-build: ${cause.message}"
    case ReferenceBuildNotYet(cause)  => s"--reference-build: ${cause.message}"
    case LeiosStoreRequired(build) =>
      s"--db: the build ${build.name} applies a certifying block from its endorser-block store, " +
        "which this build keeps in the database directory; give one with --db or the " +
        "configuration's DatabasePath"
    case PlutusVmUnknown(cause) => s"--plutus-vm: ${cause.message}"
    case JitWorkaroundMissing(name, version, options) =>
      s"this JVM ($name $version) can compile the node's code wrongly, so that a read gives null, 0 or " +
        s"false (issue 1521); start java with ${options.mkString(" ")} before -jar or the main class, " +
        "as the scarab-jvm launcher does. --jit-workaround optional starts the node all the same"
    case PlutusVmForgingUnsupported(vm) =>
      s"--forge cannot be used with --plutus-vm ${vm.name}: block production with Scalus waits " +
        "for the full Scalus mode (ADR 0027)"
    case PlutusVmBuildUnsupported(vm, build, release) =>
      s"--plutus-vm ${vm.name} does not support reference build ${build.name} " +
        s"($release) on this Scalus artifact (ADR 0027)"
    case PlutusVmDatabaseMismatch(database, recorded, requested) =>
      s"database $database was used with evaluation-only --plutus-vm ${recorded.name} and cannot " +
        s"be opened with --plutus-vm ${requested.name}; use a separate --db, or remove " +
        s"$database/snapshots, $database/utxo and $database/.plutus-vm-scalus to replay from immutable chunks"
    case MempoolCapacity(actual) =>
      s"configuration MempoolCapacityBytesOverride: ${actual.noSpaces} is neither a number of bytes from 0 to 4294967295 nor NoOverride"
    case MempoolTimeouts(_)            => "Mempool timeouts must be either all set or all unset"
    case ListenAddress(address, cause) => s"--listen $address: ${cause.show}"
    case OutboundLimitBelowTargets(limit, established, establishedBig) =>
      s"the outbound connection limit $limit is below ${established + establishedBig}, the " +
        s"connections the peer governor dials and uses at once ($established established, " +
        s"$establishedBig established big ledger; local roots are not counted)"
    case WithUsage(cause, usage) => s"${cause.message}\n$usage"
    case Ancillary(cause)        => cause.message
    // the case's own shape, as `toString` writes it, with the value bounded as every refused value is
    case TopologyPort(actual) => s"TopologyPort(${json.JsonPreview.of(actual)})"
    case _                    => toString

/** Why `fromAvvmVK` refuses an AVVM key (`AvvmVKError`,
  * `Cardano/Crypto/Signing/Redeem/VerificationKey.hs:94-98`, cardano-crypto-wrapper 1.7.0.0).
  */
enum AvvmKeyError:
  /** `ApeAddressFormat`: not base64 in either alphabet, padded and canonical. */
  case Format

  /** `ApeAddressLength`: a key of other than 32 bytes. */
  case Length(actual: Int)

/** A genesis file of the Shelley-based eras. */
enum GenesisFile:
  case Shelley, Alonzo, Conway, Dijkstra

  def label: String = this match
    case Shelley  => "Shelley"
    case Alonzo   => "Alonzo"
    case Conway   => "Conway"
    case Dijkstra => "Dijkstra"

/** Why the reference's genesis parser refuses a field ([[GenesisSchema]]). */
enum GenesisFieldError:
  /** `.:` of an absent key. */
  case Missing

  /** A JSON value of another type than the instance reads (`typeMismatch`). */
  case Kind(expected: json.JsonKind, found: json.JsonKind)

  /** A number its instance refuses. */
  case Number(cause: json.NumberError)

  /** A text outside the values the instance knows (`Network`, the `Nonce` tag). */
  case Choice(value: String, allowed: Vector[String])

  /** Hexadecimal text of the wrong length or alphabet (a hash). */
  case Hash(expectedBytes: Int, value: String)

  /** A value a reader of its own refuses: an address ([[GenesisState.address]]) or a credential
    * ([[GenesisState.credential]]).
    */
  case Nested(cause: ConfigProblem)

  def message: String = this match
    case Missing                => "key not found"
    case Kind(expected, found)  => s"expected $expected, but encountered $found"
    case Number(cause)          => cause.message
    case Choice(value, allowed) => s"$value is not one of ${allowed.mkString(", ")}"
    case Hash(bytes, value)     => s"expected $bytes bytes of hexadecimal, got $value"
    case Nested(cause)          => cause.message

/** A configuration field read with a number instance of the reference: the hard-fork triggers of
  * the test networks, `Maybe EpochNo` and `Maybe Word` (cardano-node 11.1.3
  * `cardano-node/src/Cardano/Node/Types.hs:301-376`, read by `.:?` in
  * `Configuration/POM.hs:670-690`).
  */
enum ConfigNumberField:
  case HardForkAtEpoch(era: Era)
  case HardForkAtVersion(era: Era)
  case DijkstraHardForkAtEpoch, DijkstraHardForkAtVersion

  /** The JSON key. */
  def key: String = this match
    case HardForkAtEpoch(era)      => s"Test${era}HardForkAtEpoch"
    case HardForkAtVersion(era)    => s"Test${era}HardForkAtVersion"
    case DijkstraHardForkAtEpoch   => "TestDijkstraHardForkAtEpoch"
    case DijkstraHardForkAtVersion => "TestDijkstraHardForkAtVersion"

/** A number of the topology file (`FromJSON (NetworkTopology UseBootstrapPeers PeerTrustable)`,
  * cardano-diffusion `orphan-instances/Cardano/Network/OrphanInstances.hs:117-120` at
  * ouroboros-network c5117705, `:103-106` at 4646039f and 2f1c154f).
  */
enum TopologyNumberField:
  /** `valency`, or `hotValency`, of a local root group: a `HotValency`, an `Int`. */
  case HotValency

  /** `warmValency` of a local root group: a `WarmValency`, an `Int`. */
  case WarmValency

  /** `useLedgerAfterSlot`: any JSON number (`FromJSON UseLedgerPeers`). */
  case UseLedgerAfterSlot

  /** The JSON key. */
  def key: String = this match
    case HotValency         => "hotValency"
    case WarmValency        => "warmValency"
    case UseLedgerAfterSlot => "useLedgerAfterSlot"

/** A Shelley genesis field read with a number instance of the reference. */
enum GenesisNumberField:
  case ActiveSlotsCoeff, SecurityParam, EpochLength, SlotsPerKESPeriod, MaxKESEvolutions,
    SlotLength, MaxLovelaceSupply

  /** The JSON key. */
  def key: String = this match
    case ActiveSlotsCoeff  => "activeSlotsCoeff"
    case SecurityParam     => "securityParam"
    case EpochLength       => "epochLength"
    case SlotsPerKESPeriod => "slotsPerKESPeriod"
    case MaxKESEvolutions  => "maxKESEvolutions"
    case SlotLength        => "slotLength"
    case MaxLovelaceSupply => "maxLovelaceSupply"
