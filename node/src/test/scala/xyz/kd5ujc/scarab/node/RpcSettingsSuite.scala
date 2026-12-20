// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import io.circe.{parser, Json}
import munit.FunSuite
import java.nio.file.{Files, Path}
import xyz.kd5ujc.scarab.ledger.{ConfigError, ConfigProblem}
import xyz.kd5ujc.scarab.protocol.ReferenceBuild

/** The gRPC keys of the configuration, as `parsePartialRpcConfig` and `makeRpcConfig` take them
  * (cardano-node 20629111 `Configuration/POM.hs:723-761, 1000`; 938cba99 `:415-418, 950`).
  */
class RpcSettingsSuite extends FunSuite:
  private val later = List(ReferenceBuild.Release11_2, ReferenceBuild.Leios)

  private val socket = "RpcSocketPath" -> Json.fromString("rpc.sock")
  private val address = "RpcListenAddress" -> Json.fromString("::1")
  private val port = "RpcListenPort" -> Json.fromInt(65535)
  private val certificate = "RpcTlsCertificateFile" -> Json.fromString("cert.pem")
  private val key = "RpcTlsPrivateKeyFile" -> Json.fromString("key.pem")
  private val chain = "RpcTlsChainCertificateFiles" -> Json.arr(Json.fromString("ca.pem"))
  private val enabled = "EnableRpc" -> Json.True

  private def read(
      build: ReferenceBuild,
      fields: (String, Json)*
  ): Either[ConfigError, RpcSettings] =
    NodeConfig.parse(build)(Json.obj(fields*).noSpaces).map(_.settings.rpc)

  private def cause(read: Either[ConfigError, RpcSettings]): Option[RpcConfigError] = read match
    case Left(ConfigError(ConfigProblem.Ancillary(e: RpcConfigError))) => Some(e)
    case _                                                             => None

  test("every combination of the listener's keys is taken or refused as the reference does") {
    // the clauses of `parseRpcTlsFiles` and `parsePartialRpcConfig`, in their order
    def expected(s: Boolean, a: Boolean, p: Boolean, c: Boolean, k: Boolean, h: Boolean) =
      if c != k then Some(RpcConfigError.TlsFilesApart)
      else if h && !c then Some(RpcConfigError.ChainWithoutTls)
      else if s && a then Some(RpcConfigError.SocketWithAddress)
      else if s && p then Some(RpcConfigError.SocketWithPort)
      else if s && c then Some(RpcConfigError.SocketWithTls)
      else if a && !p then Some(RpcConfigError.AddressWithoutPort)
      else if c && !p then Some(RpcConfigError.TlsWithoutPort)
      else None
    val bools = List(false, true)
    for
      build <- later
      s <- bools
      a <- bools
      p <- bools
      c <- bools
      k <- bools
      h <- bools
    do
      val fields =
        List(s -> socket, a -> address, p -> port, c -> certificate, k -> key, h -> chain)
          .collect { case (true, field) => field }
      val result = read(build, enabled :: fields*)
      expected(s, a, p, c, k, h) match
        case None => assertEquals(result, Right(RpcSettings.Enabled), s"${build.name} $fields")
        case some => assertEquals(cause(result), some, s"${build.name} $fields")
  }

  test("the 11.1 build reads EnableRpc and RpcSocketPath alone, as cardano-node 11.1.3 does") {
    val build = ReferenceBuild.Release11_1
    assertEquals(read(build, socket, address, chain), Right(RpcSettings.Disabled))
    assertEquals(
      NodeConfig
        .parse(build)(Json.obj(enabled, socket, address, port, certificate, key, chain).noSpaces)
        .map(_.ignoredKeys.toSet),
      Right(Set(address._1, port._1, certificate._1, key._1, chain._1))
    )
    later.foreach(b =>
      assertEquals(
        NodeConfig
          .parse(b)(Json.obj(enabled, address, port, certificate, key, chain).noSpaces)
          .map(_.ignoredKeys),
        Right(Nil)
      )
    )
  }

  test("a value of another type is refused, and null is an absent key") {
    ReferenceBuild.values.foreach { build =>
      assert(read(build, "EnableRpc" -> Json.fromString("true")).isLeft, build.name)
      assert(read(build, "RpcSocketPath" -> Json.fromInt(1)).isLeft, build.name)
      assertEquals(read(build, "EnableRpc" -> Json.Null), Right(RpcSettings.Disabled))
    }
    later.foreach { build =>
      List(65536, -1).foreach(n =>
        assert(read(build, "RpcListenPort" -> Json.fromInt(n)).isLeft, s"${build.name} $n")
      )
      assert(
        read(
          build,
          port,
          certificate,
          key,
          "RpcTlsChainCertificateFiles" -> Json.fromString("a")
        ).isLeft
      )
      assertEquals(
        cause(read(build, port, "RpcListenAddress" -> Json.fromString("localhost"))),
        Some(RpcConfigError.AddressUnread("localhost"))
      )
      assertEquals(
        cause(read(build, port, "RpcListenAddress" -> Json.fromInt(1))),
        Some(RpcConfigError.AddressNotText(Json.fromInt(1)))
      )
      assertEquals(
        read(build, socket, "RpcListenAddress" -> Json.Null, "RpcListenPort" -> Json.Null),
        Right(RpcSettings.Disabled)
      )
    }
  }

  test("the operator reads the reference's words") {
    def line(result: Either[ConfigError, RpcSettings]) = result.left.toOption.map(_.message)
    // what cardano-node 11.1.3 and 11.2.4 print after "Error in creating the NodeConfiguration: "
    assertEquals(
      line(
        RpcSettings.Enabled.withNodeSocket(None).left.map(_.refusal).map(_ => RpcSettings.Enabled)
      ),
      Some(
        "config: Configuration error: gRPC endpoint was enabled but node socket file was not " +
          "specified. Cannot run gRPC server without node socket."
      )
    )
    // what cardano-node 11.2.4 prints after "Error in $: " and "Error in $.RpcListenAddress: "
    later.foreach { build =>
      assertEquals(
        line(read(build, socket, port)),
        Some("config: RpcSocketPath and RpcListenPort are mutually exclusive")
      )
      assertEquals(
        line(read(build, port, "RpcListenAddress" -> Json.fromString("nowhere"))),
        Some("config: Parsing of IP failed: nowhere")
      )
    }
  }

  private val genesis = FunFixture[Path](
    _ => Files.createTempDirectory("scarab-rpc-keys"),
    dir =>
      Files.list(dir).toArray.foreach { case file: Path => Files.delete(file) }
      Files.delete(dir)
  )

  genesis.test(
    "EnableRpc without the node's socket flag is refused as the configuration is read, whatever " +
      "the file's SocketPath"
  ) { dir =>
    // `nodeSetup` is the step before the start removes a stale socket
    val committed = Path.of("fixtures/eras/genesis")
    Files.list(committed).toArray.foreach { case file: Path =>
      Files.copy(file, dir.resolve(file.getFileName))
    }
    val configuration = parser
      .parse(Files.readString(committed.resolve("configuration.yaml")))
      .fold(e => fail(e.message), identity)
    def started(build: ReferenceBuild, fields: Seq[(String, Json)], flags: String*) =
      val config = dir.resolve("config.json")
      Files.writeString(config, configuration.deepMerge(Json.obj(fields*)).noSpaces)
      val options = Main
        .parse(
          List("run", "--peer", "127.0.0.1:3001", "--reference-build", build.name) ++
            List("--config", config.toString, "--genesis-dir", dir.toString) ++ flags
        )
        .fold(e => fail(e.message), identity)
      Main.nodeSetup(options).map(_.config.settings.rpc)
    val path = "SocketPath" -> Json.fromString("node.sock")
    // the check is one for every build; 11.2 is refused before its files are read until it runs (#1002)
    List(ReferenceBuild.Release11_1, ReferenceBuild.Leios).foreach { build =>
      assertEquals(
        cause(started(build, Seq(enabled, path))),
        Some(RpcConfigError.NodeSocketMissing),
        build.name
      )
      assertEquals(
        started(build, Seq(enabled), "--local-socket", "n.sock"),
        Right(RpcSettings.Enabled),
        build.name
      )
      assertEquals(started(build, Seq(path)), Right(RpcSettings.Disabled), build.name)
      assertEquals(
        cause(started(build, Seq(enabled, "ShelleyGenesisFile" -> Json.fromString("absent")))),
        Some(RpcConfigError.NodeSocketMissing),
        s"${build.name}: before a genesis is read"
      )
    }
  }

  test("the keys are refused after each of the mempool's time limits, before all of them") {
    def limit(value: Json) =
      read(ReferenceBuild.Release11_2, "MempoolTimeoutSoft" -> value, socket, port)
    assertEquals(cause(limit(Json.fromInt(1))), Some(RpcConfigError.SocketWithPort))
    limit(Json.fromString("1s")) match
      case Left(ConfigError(ConfigProblem.Ancillary(e: ConfigFieldError))) =>
        assert(e.message.contains("MempoolTimeoutSoft"), e.message)
      case other => fail(s"read as $other")
  }
