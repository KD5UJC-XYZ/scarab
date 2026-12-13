// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.syntax.all.*
import com.comcast.ip4s.{Ipv4Address, Port}
import xyz.kd5ujc.scarab.ledger.{ConfigError, ConfigProblem}
import xyz.kd5ujc.scarab.node.log.Format

/** The command that runs the node: `follow`, with Scarab's own flags, or `run`, which takes the
  * flags of `cardano-node run` besides (cardano-node 11.1.3, `Cardano/Node/Parsers.hs` 53-110), so
  * that a tool that starts the reference node starts this one with the same command line (#222; the
  * benchmarking workbench, #1742).
  */
enum Command:
  case Follow, Run

  /** A flag with its value attached (`--port=3001`) as the flag and its value: `run` takes it, as
    * the reference's parser does (optparse-applicative 0.18.1 `Options/Applicative/Common.hs`
    * 121-126); `follow` takes none.
    */
  def attached(token: String): Option[(String, String)] = this match
    case Follow => None
    case Run    => RunFlags.attached(token)

  /** The format of stdout unless `--log-stdout` names one: the reference's, under `run`, as its
    * root's default backend is `Stdout MachineFormat` (hermod-tracing 3d7aeb85
    * `trace-dispatcher/src/Cardano/Logging/ConfigurationParser.hs` 183-184).
    */
  def stdoutFormat: Format = this match
    case Follow => Format.Json
    case Run    => Format.Cardano

  /** The database where neither the flags nor the configuration file name one: the reference's,
    * under `run` ([[RunFlags.DefaultDatabase]]).
    */
  def defaultDatabase: Option[java.nio.file.Path] = this match
    case Follow => None
    case Run    => Some(java.nio.file.Path.of(RunFlags.DefaultDatabase))

  /** The query listener where neither `--query-listen` nor `--query-port` names one: `follow` 's on
    * the loopback port [[QueryListen.DefaultPort]], `run` 's none, as the reference has no such
    * listener, so that several nodes started by one tool on one host do not claim the same port.
    */
  def defaultQuery: QueryListen = this match
    case Follow => QueryListen.Loopback(QueryListen.DefaultPort)
    case Run    => QueryListen.Off

  /** Whether this command takes `name` besides `follow`'s flags. */
  def adds(name: String): Boolean = this match
    case Follow => false
    case Run    => RunFlags.Names(name)

/** The flags of `cardano-node run` that `run` takes, and how they become `follow`'s options. */
object RunFlags:
  /** The reference's names of options `follow` has under names of its own (`Parsers.hs` 59 and
    * 151-160, 282-290, 369-412).
    */
  val Aliases: Map[String, String] = Map(
    "database-path" -> "db",
    "socket-path" -> "local-socket",
    "shelley-vrf-key" -> "vrf-skey",
    "shelley-kes-key" -> "kes-skey",
    "shelley-operational-certificate" -> "opcert"
  )

  /** The address and the port the node listens on (`Parsers.hs` 209-250). */
  val HostAddr: String = "host-addr"
  val PortFlag: String = "port"

  /** The flags `run` takes besides `follow`'s. */
  val Names: Set[String] = Aliases.keySet ++ Set(HostAddr, PortFlag)

  /** What the reference reads when a path is not given (`defaultPartialNodeConfiguration`,
    * `Cardano/Node/Configuration/POM.hs` 729-734).
    */
  val DefaultConfig: String = "configuration/cardano/mainnet-config.json"
  val DefaultTopology: String = "configuration/cardano/mainnet-topology.json"
  val DefaultDatabase: String = "mainnet/db/"

  /** The credentials whose presence makes the node a block producer: the reference forges with them
    * and needs no flag of its own for it.
    */
  private val Credentials: Set[String] = Set("vrf-skey", "kes-skey", "opcert")

  /** An integer, as the reference's `bounded` reads one with `readEither @Integer` before it checks
    * its bounds (`Shutdown.hs` 87-92); none for any other text.
    */
  def integer(text: String): Option[BigInt] =
    Option.when(text.matches("-?[0-9]+"))(BigInt(text))

  /** `--name=value` as the flag `--name` and its value: optparse-applicative splits a long option
    * at its first `=` (`Common.hs` 121-126).
    */
  def attached(token: String): Option[(String, String)] =
    Option
      .when(token.startsWith("--"))(token.indexOf('='))
      .filter(_ > 2)
      .map(at => (token.take(at), token.drop(at + 1)))

  /** `run` 's flags as `follow` 's: the reference's names replaced by Scarab's, the address and the
    * port joined into one address to listen on, the reference's defaults where a path is missing,
    * and forging when the credentials are given.
    */
  def resolve(
      flags: Map[String, List[String]],
      usage: String
  ): Either[ConfigError, Map[String, List[String]]] =
    def refuse(problem: ConfigProblem) = ConfigError(ConfigProblem.WithUsage(problem, usage))
    def value(name: String) = flags.get(name).flatMap(_.headOption)
    def absent(names: String*) = !names.exists(flags.contains)
    for
      renamed <- Aliases.toList.foldLeftM(flags) { case (acc, (theirs, ours)) =>
        (acc.get(theirs), acc.contains(ours)) match
          case (Some(_), true) =>
            Left(refuse(ConfigProblem.ExclusiveFlags(s"--$theirs", Set(s"--$ours"))))
          case (Some(value), false) => Right(acc - theirs + (ours -> value))
          case (None, _)            => Right(acc)
      }
      listen <- (value(HostAddr), value(PortFlag)) match
        case (None, None) if renamed.contains("listen") => Right(None)
        case (_, _) if renamed.contains("listen") =>
          Left(
            refuse(
              ConfigProblem.ExclusiveFlags(
                "--listen",
                Set(HostAddr, PortFlag).filter(flags.contains).map(f => s"--$f")
              )
            )
          )
        // without an address the reference listens on every address, and without a port on one
        // the system chooses (`Configuration/Socket.hs` 174-189; `Parsers.hs` 249)
        case (host, port) =>
          (
            host.traverse(h =>
              Ipv4Address.fromString(h).toRight(refuse(ConfigProblem.FlagValue(HostAddr, h)))
            ),
            port.traverse(p =>
              Port.fromString(p).toRight(refuse(ConfigProblem.FlagValue(PortFlag, p)))
            )
          ).mapN((h, p) =>
            Some(show"${h.getOrElse(Ipv4Address.Wildcard)}:${p.getOrElse(Port.Wildcard)}")
          )
    yield renamed -- Set(HostAddr, PortFlag) ++
      listen.map(address => "listen" -> List(address)) ++
      Option.when(absent("config", "genesis-dir", "network"))("config" -> List(DefaultConfig)) ++
      Option.when(absent("topology", "peer", "network"))("topology" -> List(DefaultTopology)) ++
      Option.when(Credentials.exists(renamed.contains))("forge" -> List("true"))
