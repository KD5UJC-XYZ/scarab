// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.log

import java.io.IOException
import java.net.{InetAddress, UnknownHostException}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}
import cats.effect.Sync
import cats.effect.std.Env
import cats.syntax.all.*

/** The host a line of the reference's format names, as trace-dispatcher names it (hermod-tracing
  * trace-dispatcher-2.13.0 `trace-dispatcher/src/Cardano/Logging/Formatter.hs` 44-55): the value of
  * `TRACE_DISPATCHER_LOGGING_HOSTNAME` where it is set, else the machine's name up to its first
  * dot. `unknown` where the machine's name cannot be read, where the reference would fail. Read
  * once, when the log opens with a sink in that format.
  */
enum HostName:
  case Named(name: String)
  case Unknown

  def show: String = this match
    case Named(name) => name
    case Unknown     => "unknown"

object HostName:
  /** The variable whose value, where it is set, names the host in place of the machine's name. */
  val Variable: String = "TRACE_DISPATCHER_LOGGING_HOSTNAME"

  /** The host named by `overridden`, the value of [[Variable]], or else by `system`, the machine's
    * name, cut at its first dot as trace-dispatcher cuts it (`takeWhile (/= '.')`).
    */
  def of(overridden: Option[String], system: Option[String]): HostName =
    overridden
      .map(Named(_))
      .orElse(system.map(name => Named(name.takeWhile(_ != '.'))))
      .getOrElse(Unknown)

  /** The host, from the environment and the machine. */
  def lookup[F[_]: Sync]: F[HostName] =
    (Env.make[F].get(Variable), machine[F]).mapN(of)

  /** The machine's name as `gethostname` gives it, which the reference's `getHostName` calls,
    * without asking a resolver: the kernel's on Linux, else the JVM's, which resolves it, and none
    * where the resolver does not know it.
    */
  private def machine[F[_]: Sync]: F[Option[String]] =
    Sync[F]
      .blocking(Files.readString(Path.of("/proc/sys/kernel/hostname"), UTF_8).trim)
      .map(Option(_))
      .recoverWith { case _: IOException =>
        Sync[F]
          .blocking(InetAddress.getLocalHost.getHostName)
          .map(Option(_))
          .recover { case _: UnknownHostException => None }
      }
