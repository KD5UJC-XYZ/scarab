// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import io.circe.{parser, Json}
import munit.FunSuite
import java.nio.charset.StandardCharsets.UTF_8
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

  test("EnableRpc without the node's socket flag stops the start, whatever the file's SocketPath") {
    val dir = Path.of("fixtures/eras/genesis")
    def started(build: ReferenceBuild, fields: Seq[(String, Json)], flags: String*) =
      val setup = NodeSetup
        .fromFiles(build) { name =>
          Option.when(Files.exists(dir.resolve(name))) {
            val bytes = Files.readAllBytes(dir.resolve(name))
            if name == "configuration.yaml" then
              parser
                .parse(new String(bytes, UTF_8))
                .fold(e => fail(e.message), _.deepMerge(Json.obj(fields*)))
                .noSpaces
                .getBytes(UTF_8)
            else bytes
          }
        }
        .fold(e => fail(e.message), identity)
      val options = Main
        .parse(List("run", "--peer", "127.0.0.1:3001") ++ flags)
        .fold(e => fail(e.message), identity)
      Main.completed(options, setup, None).map(_ => RpcSettings.Enabled)
    val file = Seq("--config", "c.json")
    val path = "SocketPath" -> Json.fromString("node.sock")
    ReferenceBuild.values.foreach { build =>
      assertEquals(
        cause(started(build, Seq(enabled, path), file*)),
        Some(RpcConfigError.NodeSocketMissing),
        build.name
      )
      assert(started(build, Seq(enabled), (file ++ Seq("--local-socket", "n.sock"))*).isRight)
      assert(started(build, Seq(path), file*).isRight)
    }
  }
