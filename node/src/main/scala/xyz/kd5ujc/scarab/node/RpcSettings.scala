// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.syntax.all.*
import io.circe.Json
import xyz.kd5ujc.scarab.codec.WordedError
import xyz.kd5ujc.scarab.ledger.{ConfigError, ConfigProblem}
import xyz.kd5ujc.scarab.ledger.json.JsonPreview
import xyz.kd5ujc.scarab.protocol.ReferenceBuild

/** What the configuration asks of the reference's gRPC server (`EnableRpc`; absent is disabled,
  * `makeRpcConfig`). Scarab runs no such server: the keys are read for the configurations the
  * reference refuses to start on, and an accepted one changes nothing in this node.
  */
enum RpcSettings:
  case Disabled
  case Enabled

  /** `makeRpcConfig` (`Cardano/Rpc/Server/Config.hs:63-84` at cardano-rpc 11.2.0.0, which
    * cardano-node 11.1.3 links, and `:109-131` at 11.5.0.0, which 11.2.4 links): an enabled server
    * needs the node's own socket. The reference looks at its flag alone, `flag`: the command line's
    * `SocketConfig` replaces the file's whole (`pncSocketConfig`, a `Last`; `Parsers.hs`), the
    * file's `SocketPath` with it.
    */
  def withNodeSocket(flag: Option[String]): Either[RpcConfigError, Unit] = this match
    case Disabled => Right(())
    case Enabled  => flag.toRight(RpcConfigError.NodeSocketMissing).void

object RpcSettings:
  /** The gRPC keys as the node of `build` reads them. cardano-node 11.1.3 reads `EnableRpc` and
    * `RpcSocketPath` (`Configuration/POM.hs:415-418`, 938cba99); 11.2.4 and the Leios node read the
    * listener's address, port and TLS files too, and refuse the combinations that name no single
    * listener (`parsePartialRpcConfig`, `Configuration/POM.hs:723-761` at 20629111, `:785-823` at
    * 644be620).
    */
  private[node] def parse(
      k: ConfigFields[NodeConfig.TopLevelKey],
      build: ReferenceBuild
  ): Either[ConfigError, RpcSettings] =
    for
      enabled <- k.optional[Boolean]("EnableRpc")
      socket <- k.optional[String]("RpcSocketPath")
      _ <- build match
        case ReferenceBuild.Release11_1 => Right(())
        case ReferenceBuild.Release11_2 | ReferenceBuild.Leios | ReferenceBuild.Release12_0 =>
          listener(k, socket)
    yield if enabled.contains(true) then Enabled else Disabled

  /** The one listener of `parsePartialRpcConfig`: a socket, or an address and port with or without
    * TLS. The fields are read, and the combinations refused, in the reference's order.
    */
  private def listener(
      k: ConfigFields[NodeConfig.TopLevelKey],
      socket: Option[String]
  ): Either[ConfigError, Unit] =
    for
      address <- k.value("RpcListenAddress").traverse(readable)
      port <- k.word(16)("RpcListenPort")
      tls <- tlsFiles(k)
      _ <- (socket, address, port, tls) match
        case (Some(_), Some(_), _, _)    => refused(RpcConfigError.SocketWithAddress)
        case (Some(_), _, Some(_), _)    => refused(RpcConfigError.SocketWithPort)
        case (Some(_), _, _, Some(_))    => refused(RpcConfigError.SocketWithTls)
        case (None, Some(_), None, _)    => refused(RpcConfigError.AddressWithoutPort)
        case (None, None, None, Some(_)) => refused(RpcConfigError.TlsWithoutPort)
        case (Some(_), None, None, None) | (None, _, Some(_), _) | (None, None, None, None) =>
          Right(())
    yield ()

  /** `FromJSON NodeHostIPAddress`
    * (`cardano-node/src/Cardano/Node/Configuration/NodeAddress.hs:133-140`, cardano-node 11.2.4).
    */
  private def readable(value: Json): Either[ConfigError, Unit] = value.asString match
    case None => refused(RpcConfigError.AddressNotText(value))
    case Some(text) =>
      ReadIp.readCharacters(text).toRight(RpcConfigError.AddressUnread(text).refusal).void

  /** `parseRpcTlsFiles`: whether the certificate and its key are given. Both are, or neither. */
  private def tlsFiles(
      k: ConfigFields[NodeConfig.TopLevelKey]
  ): Either[ConfigError, Option[Unit]] =
    for
      certificate <- k.optional[String]("RpcTlsCertificateFile")
      key <- k.optional[String]("RpcTlsPrivateKeyFile")
      chain <- k.optional[Vector[String]]("RpcTlsChainCertificateFiles")
      tls <- (certificate, key, chain) match
        case (Some(_), Some(_), _)                   => Right(Some(()))
        case (None, None, None)                      => Right(None)
        case (None, None, Some(_))                   => refused(RpcConfigError.ChainWithoutTls)
        case (Some(_), None, _) | (None, Some(_), _) => refused(RpcConfigError.TlsFilesApart)
    yield tls

  private def refused[A](cause: RpcConfigError): Either[ConfigError, A] =
    Left(cause.refusal)

/** Why the reference refuses the gRPC keys of a configuration, in its own words. */
private[node] enum RpcConfigError extends WordedError:
  case SocketWithAddress
  case SocketWithPort
  case SocketWithTls
  case AddressWithoutPort
  case TlsWithoutPort
  case ChainWithoutTls
  case TlsFilesApart
  case AddressUnread(text: String)
  case AddressNotText(found: Json)
  case NodeSocketMissing

  def refusal: ConfigError = ConfigError(ConfigProblem.Ancillary(this))

  def message: String = this match
    case SocketWithAddress  => "RpcSocketPath and RpcListenAddress are mutually exclusive"
    case SocketWithPort     => "RpcSocketPath and RpcListenPort are mutually exclusive"
    case SocketWithTls      => "RpcSocketPath and TLS configuration are mutually exclusive"
    case AddressWithoutPort => "RpcListenAddress requires RpcListenPort to be set"
    case TlsWithoutPort     => "TLS configuration requires RpcListenPort to be set"
    case ChainWithoutTls =>
      "RpcTlsChainCertificateFiles requires RpcTlsCertificateFile and RpcTlsPrivateKeyFile to be set"
    case TlsFilesApart =>
      "RpcTlsCertificateFile and RpcTlsPrivateKeyFile must be set together"
    case AddressUnread(text) => s"Parsing of IP failed: $text"
    case AddressNotText(found) =>
      s"Parsing of IP failed due to type mismatch. Encountered: ${JsonPreview.of(found)}"
    case NodeSocketMissing =>
      "Configuration error: gRPC endpoint was enabled but node socket file was not specified. " +
        "Cannot run gRPC server without node socket."
