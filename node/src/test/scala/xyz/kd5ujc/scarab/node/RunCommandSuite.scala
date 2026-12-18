// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}
import cats.effect.IO
import com.comcast.ip4s.*
import fs2.Stream
import io.circe.Json
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.BlockRef
import xyz.kd5ujc.scarab.ledger.{ConfigError, ConfigProblem}
import xyz.kd5ujc.scarab.ledger.state.{BlockNo, SlotNo}
import xyz.kd5ujc.scarab.network.FailsOnUncaught
import xyz.kd5ujc.scarab.network.selection.DiffusionMode
import xyz.kd5ujc.scarab.protocol.ReferenceBuild

/** `run`: the command line of `cardano-node run` (#222), as the benchmarking workbench passes it
  * (#1742), and the limit of `--shutdown-on-slot-synced` and `--shutdown-on-block-synced`.
  */
class RunCommandSuite extends munit.CatsEffectSuite with FailsOnUncaught:
  private def parsed(args: String*): Main.Options =
    Main.parse("run" :: args.toList).fold(e => fail(e.message), identity)

  private def problem(args: String*): ConfigProblem =
    Main.parse("run" :: args.toList) match
      case Left(ConfigError(ConfigProblem.WithUsage(problem, _))) => problem
      case other => fail(s"refused with its usage, got $other")

  private def slot(n: Long) = SlotNo.fromUnsigned(n)
  private def block(n: Long) = BlockNo.fromUnsigned(n)
  private def tip(slot: Long, blockNo: Long) =
    BlockRef(BigInt(slot), Bytes.fromArray(Array.fill[Byte](32)(0)), BigInt(blockNo))

  test("the workbench's command line of a block producer is the options of follow") {
    val options = parsed(
      "--config",
      "config.json",
      "--database-path",
      "db",
      "--topology",
      "topology.json",
      "--host-addr",
      "127.0.0.1",
      "--port",
      "30001",
      "--socket-path",
      "node.socket",
      "--shelley-vrf-key",
      "../genesis/pools-keys/pool2/vrf.skey",
      "--shelley-kes-key",
      "../genesis/pools-keys/pool2/kes.skey",
      "--shelley-operational-certificate",
      "../genesis/pools-keys/pool2/opcert.cert",
      "--shutdown-on-slot-synced",
      "1200"
    )
    assertEquals(options.configFile, Some(Path.of("config.json")))
    assertEquals(options.topologyFile, Some(Path.of("topology.json")))
    assertEquals(options.db, Some(Path.of("db")))
    assertEquals(options.localSocket, Some("node.socket"))
    assertEquals(options.listen, Some(SocketAddress(ipv4"127.0.0.1", port"30001")))
    assertEquals(
      options.forge,
      Some(
        Main.ForgeFiles(
          Path.of("../genesis/pools-keys/pool2/vrf.skey"),
          Path.of("../genesis/pools-keys/pool2/kes.skey"),
          Path.of("../genesis/pools-keys/pool2/opcert.cert")
        )
      )
    )
    assertEquals(options.shutdownOn, Some(ShutdownOn.Slot(slot(1200))))
  }

  test("without its flags run takes the reference's defaults, and listens on every address") {
    val options = parsed()
    assertEquals(options.configFile, Some(Path.of(RunFlags.DefaultConfig)))
    assertEquals(options.topologyFile, Some(Path.of(RunFlags.DefaultTopology)))
    assertEquals(options.db, None)
    assertEquals(options.command.defaultDatabase, Some(Path.of(RunFlags.DefaultDatabase)))
    assertEquals(options.listen, Some(SocketAddress(ipv4"0.0.0.0", port"0")))
    assertEquals(options.forge, None)
    assertEquals(options.shutdownOn, None)
    assertEquals(parsed("--port", "3001").listen, Some(SocketAddress(ipv4"0.0.0.0", port"3001")))
  }

  test("an option given twice is refused, as the reference's parser takes each once") {
    List("--database-path", "--socket-path", "--config", "--topology", "--host-addr", "--port")
      .foreach(flag =>
        assertEquals(problem(flag, "1", flag, "2"), ConfigProblem.DuplicateFlag(flag), flag)
      )
    assertEquals(
      problem("--shutdown-on-slot-synced", "5", "--shutdown-on-slot-synced", "7"),
      ConfigProblem.DuplicateFlag("--shutdown-on-slot-synced")
    )
    assertEquals(
      problem("--shutdown-on-slot-synced", "5", "--shutdown-on-block-synced", "7"),
      ConfigProblem.ExclusiveFlags("--shutdown-on-slot-synced", Set("--shutdown-on-block-synced"))
    )
  }

  test("run takes a value attached with =, as the reference does, and follow does not") {
    val options = parsed("--port=3001", "--database-path=db=1", "--shutdown-on-block-synced=7")
    assertEquals(options.listen, Some(SocketAddress(ipv4"0.0.0.0", port"3001")))
    assertEquals(options.db, Some(Path.of("db=1")))
    assertEquals(options.shutdownOn, Some(ShutdownOn.Block(block(7))))
    assertEquals(problem("--port="), ConfigProblem.FlagValue("port", ""))
    assertEquals(
      problem("--start-as-non-producing-node=--port=3001"),
      ConfigProblem.UnknownFlag("--start-as-non-producing-node=--port=3001")
    )
    assertEquals(problem("--forge=true"), ConfigProblem.UnknownFlag("--forge=true"))
    assertEquals(
      problem("--plutus-vm=own"),
      ConfigProblem.PlutusVmUnknown(xyz.kd5ujc.scarab.plutus.UnknownPlutusVm("own"))
    )
    assertEquals(problem("--rules=old"), ConfigProblem.RemovedFlag("rules"))
    assertEquals(Command.Run.attached("--db=db"), Some(("--db", "db")))
    assertEquals(Command.Follow.attached("--db=db"), None)
    assertEquals(Command.Run.attached("--=db"), None)
  }

  test("in InitiatorOnly mode no node-to-node server listens, whatever the address and port") {
    val options = parsed("--port", "3001")
    val initiatorOnly = ConfigSettings(diffusionMode = Some(DiffusionMode.InitiatorOnly))
    assertEquals(Main.listenAddress(options, initiatorOnly), None)
    assertEquals(
      Main.listenAddress(options, ConfigSettings()),
      Some(SocketAddress(ipv4"0.0.0.0", port"3001"))
    )
    assertEquals(
      Main.listenAddress(
        options,
        ConfigSettings(diffusionMode = Some(DiffusionMode.InitiatorAndResponder))
      ),
      Some(SocketAddress(ipv4"0.0.0.0", port"3001"))
    )
  }

  test("run opens no query listener unless asked, as the reference has none; follow does") {
    assertEquals(parsed().query, QueryListen.Off)
    assertEquals(parsed("--query-port", "7072").query, QueryListen.Loopback(port"7072"))
    assertEquals(
      Main.parse(List("follow", "--peer", "127.0.0.1:3001", "--network", "preview")).map(_.query),
      Right(QueryListen.Loopback(QueryListen.DefaultPort))
    )
  }

  test("a credential given twice is refused, as the reference's optional refuses it") {
    assertEquals(
      problem("--shelley-vrf-key", "a", "--shelley-vrf-key", "b"),
      ConfigProblem.DuplicateFlag("--shelley-vrf-key")
    )
  }

  test("a credential alone makes the node forge, and the others are missing") {
    assertEquals(problem("--shelley-kes-key", "kes.skey"), ConfigProblem.FlagValue("vrf-skey", ""))
  }

  test("a reference flag and Scarab's name of the same option are not given together") {
    assertEquals(
      problem("--database-path", "a", "--db", "b"),
      ConfigProblem.ExclusiveFlags("--database-path", Set("--db"))
    )
    assertEquals(
      problem("--port", "1", "--listen", "127.0.0.1:2"),
      ConfigProblem.ExclusiveFlags("--listen", Set("--port"))
    )
  }

  test("an address that is not IPv4, a port out of range and a limit out of Word64 are refused") {
    assertEquals(problem("--host-addr", "::1"), ConfigProblem.FlagValue("host-addr", "::1"))
    assertEquals(problem("--port", "65536"), ConfigProblem.FlagValue("port", "65536"))
    assertEquals(
      problem("--shutdown-on-block-synced", "-1"),
      ConfigProblem.FlagValue("shutdown-on-block-synced", "-1")
    )
    assertEquals(
      problem("--shutdown-on-slot-synced", "18446744073709551616"),
      ConfigProblem.FlagValue("shutdown-on-slot-synced", "18446744073709551616")
    )
    assert(
      Main.parse(List("run", "--shutdown-on-slot-synced", "18446744073709551615")).isRight,
      "the largest Word64"
    )
  }

  test("follow takes the shutdown flags, one of them, and not the reference's other names") {
    val base = List("follow", "--genesis-dir", "/g", "--peer", "127.0.0.1:3001")
    assertEquals(
      Main.parse(base ++ List("--shutdown-on-block-synced", "9")).map(_.shutdownOn),
      Right(Some(ShutdownOn.Block(block(9))))
    )
    Main.parse(
      base ++ List("--shutdown-on-slot-synced", "1", "--shutdown-on-block-synced", "2")
    ) match
      case Left(ConfigError(ConfigProblem.WithUsage(found, _))) =>
        assertEquals(
          found,
          ConfigProblem.ExclusiveFlags(
            "--shutdown-on-slot-synced",
            Set("--shutdown-on-block-synced")
          )
        )
      case other => fail(s"both limits are refused, got $other")
    Main.parse(base ++ List("--database-path", "db")) match
      case Left(ConfigError(ConfigProblem.WithUsage(found, _))) =>
        assertEquals(found, ConfigProblem.UnknownFlag("--database-path"))
      case other => fail(s"follow keeps its own names, got $other")
  }

  test("the limit is reached at its slot or block number or past it, never at the origin") {
    assertEquals(ShutdownOn.Slot(slot(10)).reachedBy(None), false)
    assertEquals(ShutdownOn.Block(block(0)).reachedBy(None), false)
    assertEquals(ShutdownOn.Slot(slot(10)).reachedBy(Some(tip(9, 100))), false)
    assertEquals(ShutdownOn.Slot(slot(10)).reachedBy(Some(tip(10, 1))), true)
    assertEquals(ShutdownOn.Slot(slot(10)).reachedBy(Some(tip(12, 1))), true)
    assertEquals(ShutdownOn.Block(block(5)).reachedBy(Some(tip(100, 4))), false)
    assertEquals(ShutdownOn.Block(block(5)).reachedBy(Some(tip(1, 5))), true)
  }

  test("the watcher answers the first tip that reaches the limit") {
    val tips = Stream[IO, Option[BlockRef]](None, Some(tip(3, 1)), Some(tip(7, 2)), Some(tip(9, 3)))
    ShutdownOn.reached[IO](ShutdownOn.Slot(slot(5)), tips).assertEquals(Some(tip(7, 2))) *>
      ShutdownOn.reached[IO](ShutdownOn.Block(block(4)), tips).assertEquals(None)
  }

  test("the shutdown lines carry the reference's fields") {
    assertEquals(
      ShutdownOn.Slot(slot(1200)).json,
      Json.obj("tag" -> Json.fromString("ASlot"), "contents" -> Json.fromBigInt(1200))
    )
    assertEquals(
      ShutdownOn.Block(block(3)).json,
      Json.obj("tag" -> Json.fromString("ABlock"), "contents" -> Json.fromBigInt(3))
    )
    assertEquals(
      ShutdownOn.Slot(slot(1200)).reason(tip(1201, 60)),
      "spawnLimitTerminator: reached target slot SlotNo 1201"
    )
    assertEquals(
      ShutdownOn.Block(block(60)).reason(tip(1201, 60)),
      "spawnLimitTerminator: reached target block BlockNo 60"
    )
  }

  /** The eras genesis fixture, its configuration naming `DatabasePath` where `database` is given.
    */
  private def setup(database: Option[String]): NodeSetup =
    val dir = Path.of("fixtures/eras/genesis")
    def read(name: String): Option[Array[Byte]] =
      Option.when(Files.exists(dir.resolve(name))) {
        val bytes = Files.readAllBytes(dir.resolve(name))
        (name, database) match
          case ("configuration.yaml", Some(path)) =>
            io.circe.parser
              .parse(new String(bytes, UTF_8))
              .fold(e => fail(e.message), _.mapObject(_.add("DatabasePath", Json.fromString(path))))
              .noSpaces
              .getBytes(UTF_8)
          case _ => bytes
      }
    NodeSetup.fromFiles(ReferenceBuild.Default)(read).fold(e => fail(e.message), identity)

  test("under run the configuration file's DatabasePath comes before the reference's default") {
    def database(options: Main.Options, file: Option[String]) =
      Main.completed(options, setup(file), None).fold(e => fail(e.message), _._1.db)
    val run = parsed("--peer", "127.0.0.1:3001")
    assertEquals(database(run, Some("file-db")), Some(Path.of("file-db")))
    assertEquals(database(run, None), Some(Path.of(RunFlags.DefaultDatabase)))
    assertEquals(
      database(parsed("--peer", "127.0.0.1:3001", "--database-path", "flag-db"), Some("file-db")),
      Some(Path.of("flag-db"))
    )
    val follow = Main
      .parse(List("follow", "--config", "c.json", "--peer", "127.0.0.1:3001"))
      .fold(e => fail(e.message), identity)
    assertEquals(database(follow, None), None)
  }

  test(
    "run refuses --plutus-vm scalus with forging credentials even when only one credential is given"
  ) {
    val base = List("run", "--config", "c.json", "--topology", "t.json", "--plutus-vm", "scalus")
    val complete =
      base ++ List(
        "--shelley-vrf-key",
        "v",
        "--shelley-kes-key",
        "k",
        "--shelley-operational-certificate",
        "o"
      )
    val partial = base ++ List("--shelley-vrf-key", "v")
    for args <- List(complete, partial) do
      Main.parse(args) match
        case Left(
              ConfigError(
                ConfigProblem.WithUsage(
                  ConfigProblem.PlutusVmForgingUnsupported(
                    xyz.kd5ujc.scarab.plutus.PlutusVm.Scalus
                  ),
                  _
                )
              )
            ) =>
          ()
        case other => fail(s"expected PlutusVmForgingUnsupported for $args, got $other")
  }
