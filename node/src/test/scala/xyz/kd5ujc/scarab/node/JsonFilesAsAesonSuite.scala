// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import io.circe.Json
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}
import munit.FunSuite
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.{ConfigError, ConfigProblem, PreprodDeepTx}
import xyz.kd5ujc.scarab.ledger.json.{AesonFile, NativeJson}
import xyz.kd5ujc.scarab.node.FileText.*
import xyz.kd5ujc.scarab.protocol.ReferenceBuild

/** The node's start reads each JSON file the reference reads with aeson as aeson reads it (#1572):
  * of a repeated key the first value, invalid UTF-8 refused, and the check for input after the
  * value made once the file's typed reader has read it. The genesis files are read by
  * `NodeSetup.fromFiles`, as the node reads them at start.
  */
class JsonFilesAsAesonSuite extends FunSuite:
  private val devnet = Path.of("fixtures/devnet/lsq/genesis")
  private val leios = Path.of("fixtures/leios/testnet/config")
  private val leiosW49 = Path.of("fixtures/leios/testnet-w49/config")

  private def file(dir: Path, name: String): Option[Array[Byte]] =
    Option.when(Files.exists(dir.resolve(name)))(Files.readAllBytes(dir.resolve(name)))

  private def bytesOf(dir: Path, name: String): Array[Byte] =
    file(dir, name).getOrElse(fail(s"no $name in $dir"))

  /** `bytes` with `member` (`"key": value`) as the object's first member. */
  private def first(bytes: Array[Byte], member: String): Array[Byte] =
    val at = bytes.indexOf('{'.toByte) + 1
    bytes.take(at) ++ s"$member,".getBytes(UTF_8) ++ bytes.drop(at)

  /** `bytes` with `member` as the object's last member. */
  private def last(bytes: Array[Byte], member: Array[Byte]): Array[Byte] =
    val at = bytes.lastIndexOf('}'.toByte)
    bytes.take(at) ++ ",".getBytes(UTF_8) ++ member ++ bytes.drop(at)

  private def last(bytes: Array[Byte], member: String): Array[Byte] =
    last(bytes, member.getBytes(UTF_8))

  // `"note": "` 0xff `"`
  private val invalidUtf8: Array[Byte] =
    "\"note\": \"".getBytes(UTF_8) ++ Array(0xff.toByte) ++ "\"".getBytes(UTF_8)

  private def trailing(bytes: Array[Byte]): Array[Byte] = bytes ++ " x".getBytes(UTF_8)

  private val refusedUtf8 = NativeJson.DecodeError.Syntax(NativeJson.Error.InvalidUtf8Stream)

  private def checkpointsOf(name: String, bytes: Array[Byte]) =
    CheckpointsFile.parse(name, Bytes.fromArray(bytes))

  /** The devnet's start with `name` replaced by `bytes`. */
  private def devnetStart(name: String, bytes: Array[Byte]): Either[ConfigError, NodeSetup] =
    NodeSetup.fromFiles(ReferenceBuild.Default)(n =>
      Option.when(n == name)(bytes).orElse(file(devnet, n))
    )

  private val devnetBase = NodeSetup
    .fromFiles(ReferenceBuild.Default)(file(devnet, _))
    .fold(e => fail(e.message), identity)

  // a key each file's typed reader reads
  private val genesisKeys = Vector(
    "shelley-genesis.json" -> "networkMagic",
    "alonzo-genesis.json" -> "collateralPercentage",
    "conway-genesis.json" -> "govActionDeposit"
  )

  genesisKeys.foreach { (name, key) =>
    test(s"$name: a repeated key is read as its first value, as aeson reads it") {
      val original = bytesOf(devnet, name)
      // the last value would not read; the first is the file's own
      assertEquals(
        devnetStart(name, last(original, s""""$key": {"bogus": []}""")).map(_.ledgerConfig),
        Right(devnetBase.ledgerConfig)
      )
      // the first value is the one that does not read: a typed refusal, not a syntax one
      val refused = devnetStart(name, first(original, s""""$key": {"bogus": []}"""))
      assert(
        refused.left.exists(e =>
          e.problem match
            case ConfigProblem.AesonSyntax(_, _) => false
            case _                               => true
        ),
        s"$refused"
      )
    }

    test(s"$name: invalid UTF-8 is refused as aeson refuses it") {
      assertEquals(
        devnetStart(name, last(bytesOf(devnet, name), invalidUtf8)).left.map(_.problem),
        Left(ConfigProblem.AesonSyntax(name, refusedUtf8))
      )
      assertEquals(
        devnetStart(name, last(bytesOf(devnet, name), invalidUtf8)).left.map(_.message),
        Left(
          s"config: $name is not JSON: Cannot decode input: Data.Text.Internal.Encoding.decodeUtf8: Invalid UTF-8 stream"
        )
      )
    }

    test(s"$name: input after the value is refused after the typed reader, as aeson refuses it") {
      val original = bytesOf(devnet, name)
      assertEquals(
        devnetStart(name, trailing(original)).left.map(_.problem),
        Left(ConfigProblem.AesonSyntax(name, NativeJson.DecodeError.TrailingGarbage))
      )
      // a typed fault and trailing input: the typed fault, as `ifromJSON` runs first
      val both = devnetStart(name, trailing(first(original, s""""$key": {"bogus": []}""")))
      assertEquals(
        both.left.map(_.problem),
        devnetStart(name, first(original, s""""$key": {"bogus": []}""")).left.map(_.problem)
      )
    }
  }

  // an array 20,000 deep, past circe's parser's depth limit; aeson reads it
  private val deep: String = "[" * 20000 + "]" * 20000

  private def isTyped(result: Either[ConfigError, ?]): Boolean =
    result.left.exists(e =>
      e.problem match
        case ConfigProblem.AesonSyntax(_, _) => false
        case _                               => true
    )

  /** The refusal's text, as the node's start shows it: written on the small stack too. */
  private def shown(result: Either[ConfigError, ?]): Option[String] =
    result.left.toOption.map(_.message)

  genesisKeys.foreach { (name, key) =>
    test(s"$name: a deep value is read, and a refusal of it shown, on a small stack") {
      val original = bytesOf(devnet, name)
      PreprodDeepTx.onSmallStack {
        assertEquals(
          devnetStart(name, last(original, s""""note": $deep""")).map(_.ledgerConfig),
          Right(devnetBase.ledgerConfig)
        )
        val read = devnetStart(name, first(original, s""""$key": $deep"""))
        assert(isTyped(read), s"${read.left.map(_.problem.getClass)}")
        assert(shown(read).exists(_.nonEmpty))
        // the whole file a deep array
        assert(shown(devnetStart(name, deep.getBytes(UTF_8))).isDefined)
      }
    }
  }

  test("alonzo-genesis.json: a deep cost model's refusal is shown on a small stack") {
    val name = "alonzo-genesis.json"
    val original = bytesOf(devnet, name)
    PreprodDeepTx.onSmallStack {
      val models = devnetStart(name, first(original, s""""costModels": $deep"""))
      assert(isTyped(models))
      assert(shown(models).exists(_.length < 200), s"${shown(models)}")
      val extra = devnetStart(name, first(original, s""""extraConfig": {"costModels": $deep}"""))
      assert(isTyped(extra))
      assert(shown(extra).exists(_.length < 200), s"${shown(extra)}")
    }
  }

  test(
    "the topology, the checkpoints file and the peer snapshot read a deep value, and show a refusal of it, on a small stack"
  ) {
    given ReferenceBuild = ReferenceBuild.Leios
    val topology = """{"localRoots": [], "publicRoots": []}""".getBytes(UTF_8)
    val checkpoints = bytesOf(Path.of("fixtures/mainnet/genesis"), "checkpoints.json")
    val snapshot = bytesOf(leios, "peer-snapshot.json")
    PreprodDeepTx.onSmallStack {
      assert(Topology.parse(Bytes.fromArray(last(topology, s""""note": $deep"""))).isRight)
      val roots = Topology.parse(Bytes.fromArray(first(topology, s""""localRoots": $deep""")))
      assert(isTyped(roots))
      assert(shown(roots).exists(_.length < 200), s"${shown(roots)}")
      val whole = Topology.parse(Bytes.fromArray(deep.getBytes(UTF_8)))
      assert(isTyped(whole))
      assert(shown(whole).exists(_.length < 200), s"${shown(whole)}")
      assert(
        checkpointsOf("checkpoints.json", last(checkpoints, s""""note": $deep""")).isRight
      )
      val list =
        checkpointsOf("checkpoints.json", first(checkpoints, s""""checkpoints": $deep"""))
      assert(isTyped(list))
      assert(shown(list).exists(_.length < 200), s"${shown(list)}")
      // a checkpoint's hash of the wrong type: circe's failure, its value shown by its start
      val hash = checkpointsOf(
        "checkpoints.json",
        s"""{"checkpoints": [{"blockNo": 1, "hash": $deep}]}""".getBytes(UTF_8)
      )
      assert(isTyped(hash))
      assert(shown(hash).exists(_.length < 200), s"${shown(hash)}")
      assert(PeerSnapshot.decode(Bytes.fromArray(last(snapshot, s""""note": $deep"""))).isRight)
      val read =
        PeerSnapshot.decode(Bytes.fromArray(first(snapshot, s""""bigLedgerPools": $deep""")))
      assert(
        read.left.exists {
          case PeerSnapshotError.NotJson(_) => false
          case _                            => true
        },
        s"$read"
      )
      assert(read.left.map(_.message).left.exists(_.nonEmpty))
    }
  }

  test(
    "a peer snapshot that is not JSON is shown with aeson's message, as the reference shows it"
  ) {
    given ReferenceBuild = ReferenceBuild.Leios
    val snapshot = bytesOf(leios, "peer-snapshot.json")
    assertEquals(
      PeerSnapshot.decode(Bytes.fromArray(trailing(snapshot))).left.map(_.message),
      Left("Cardano.Node.Configuration.TopologyP2P.readPeerSnapshotFile: Trailing garbage")
    )
    assertEquals(
      PeerSnapshotRefusal
        .UnreadableSnapshot(PeerSnapshotError.NotJson(NativeJson.DecodeError.TrailingGarbage))
        .message,
      "the Genesis peer snapshot could not be read: " +
        "Cardano.Node.Configuration.TopologyP2P.readPeerSnapshotFile: Trailing garbage"
    )
  }

  test("alonzo-genesis.json: a cost-model key refused, with or without input after the value") {
    val name = "alonzo-genesis.json"
    val original = bytesOf(devnet, name)
    // the file's own models stay; the first `extraConfig` is the one with the refused key
    val refused = first(original, """"extraConfig": {"costModels": {"Unknown": {"256": [1]}}}""")
    val expected = Left(
      ConfigProblem.GenesisCostModel(xyz.kd5ujc.scarab.ledger.CostModelProblem.UnknownKey("256"))
    )
    assertEquals(devnetStart(name, refused).left.map(_.problem), expected)
    assertEquals(devnetStart(name, trailing(refused)).left.map(_.problem), expected)
  }

  test("an injection's entry refused and input after the value: the entry's refusal") {
    // the injections are read by the files' `FromJSON` instances too, before the trailing check
    List(
      "shelley-genesis.json" -> """"extraConfig": {"stakePools": false}""",
      "conway-genesis.json" -> """"delegs": {"x": 5}""",
      "conway-genesis.json" -> """"initialDReps": {"x": 5}"""
    ).foreach { (name, member) =>
      val refused = first(bytesOf(devnet, name), member)
      val alone = devnetStart(name, refused)
      assert(isTyped(alone), s"$name $member: ${alone.left.map(_.problem)}")
      assertEquals(
        devnetStart(name, trailing(refused)).left.map(_.problem),
        alone.left.map(_.problem),
        s"$name $member"
      )
    }
  }

  test("dijkstra-genesis.json: a repeated key is read as its first value; invalid UTF-8 refused") {
    val name = "dijkstra-genesis.json"
    // the configuration without the Dijkstra file's hash, so that an edited file is read
    val config = AesonFile
      .read(Bytes.fromArray(bytesOf(leiosW49, "config.json")))
      .map(_.json.mapObject(_.remove("DijkstraGenesisHash")))
      .fold(e => fail(e.message), identity)
    def start(bytes: Array[Byte]) =
      NodeSetup.fromFiles(ReferenceBuild.Leios)(n =>
        Option
          .when(n == "config.json")(config.noSpaces.getBytes(UTF_8))
          .orElse(Option.when(n == name)(bytes))
          .orElse(file(leiosW49, n))
      )
    val original = bytesOf(leiosW49, name)
    val base = start(original).fold(e => fail(e.message), identity)
    assertEquals(
      start(last(original, """"leiosCommitteeSize": {"bogus": []}""")).map(_.ledgerConfig),
      Right(base.ledgerConfig)
    )
    assert(start(first(original, """"leiosCommitteeSize": {"bogus": []}""")).isLeft)
    assertEquals(
      start(last(original, invalidUtf8)).left.map(_.problem),
      Left(ConfigProblem.AesonSyntax(name, refusedUtf8))
    )
    assertEquals(
      start(trailing(original)).left.map(_.problem),
      Left(ConfigProblem.AesonSyntax(name, NativeJson.DecodeError.TrailingGarbage))
    )
  }

  test("the topology: a repeated key's first value, invalid UTF-8 and trailing input refused") {
    val text = """{"localRoots": [], "publicRoots": []}"""
    val original = text.getBytes(UTF_8)
    val base = parseTopology(text).fold(e => fail(e.message), identity)
    assertEquals(
      Topology.parse(Bytes.fromArray(last(original, """"localRoots": 5"""))),
      Right(base)
    )
    assert(Topology.parse(Bytes.fromArray(first(original, """"localRoots": 5"""))).isLeft)
    assertEquals(
      Topology.parse(Bytes.fromArray(last(original, invalidUtf8))).left.map(_.problem),
      Left(ConfigProblem.AesonSyntax("topology", refusedUtf8))
    )
    assertEquals(
      Topology.parse(Bytes.fromArray(trailing(original))).left.map(_.problem),
      Left(ConfigProblem.AesonSyntax("topology", NativeJson.DecodeError.TrailingGarbage))
    )
  }

  test("the checkpoints file: a repeated key's first value, invalid UTF-8 and trailing input") {
    val name = "checkpoints.json"
    val original = bytesOf(Path.of("fixtures/mainnet/genesis"), name)
    val base = checkpointsOf(name, original).fold(e => fail(e.message), identity)
    assertEquals(checkpointsOf(name, last(original, """"checkpoints": 5""")), Right(base))
    assert(checkpointsOf(name, first(original, """"checkpoints": 5""")).isLeft)
    assertEquals(
      checkpointsOf(name, last(original, invalidUtf8)).left.map(_.problem),
      Left(ConfigProblem.AesonSyntax(name, refusedUtf8))
    )
    assertEquals(
      checkpointsOf(name, trailing(original)).left.map(_.problem),
      Left(ConfigProblem.AesonSyntax(name, NativeJson.DecodeError.TrailingGarbage))
    )
  }

  test("the peer snapshot: a repeated key's first value, invalid UTF-8 and trailing input") {
    given ReferenceBuild = ReferenceBuild.Leios
    val original = bytesOf(leios, "peer-snapshot.json")
    def decode(bytes: Array[Byte]) = PeerSnapshot.decode(Bytes.fromArray(bytes))
    val base = decode(original).fold(e => fail(s"$e"), identity)
    assertEquals(decode(last(original, """"NodeToClientVersion": "x"""")), Right(base))
    assert(decode(first(original, """"NodeToClientVersion": "x"""")).isLeft)
    assertEquals(
      decode(last(original, invalidUtf8)),
      Left(PeerSnapshotError.NotJson(refusedUtf8))
    )
    assertEquals(
      decode(trailing(original)),
      Left(PeerSnapshotError.NotJson(NativeJson.DecodeError.TrailingGarbage))
    )
  }

  test("a value read for the typed readers is the file's, first values and key order kept") {
    val read = AesonFile
      .read(Bytes.fromArray("""{"b": 1, "a": 2, "b": 3}""".getBytes(UTF_8)))
      .fold(e => fail(e.message), identity)
    assertEquals(read.json, Json.obj("a" -> Json.fromInt(2), "b" -> Json.fromInt(1)))
    assertEquals(read.json.asObject.map(_.keys.toVector), Some(Vector("a", "b")))
  }
