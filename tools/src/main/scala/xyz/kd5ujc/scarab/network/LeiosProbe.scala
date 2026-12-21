// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.network

import cats.effect.{ExitCode, IO, IOApp, Ref, Resource}
import cats.mtl.{Handle, Raise}
import cats.mtl.syntax.all.*
import cats.syntax.all.*
import com.comcast.ip4s.*
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, StandardOpenOption}
import xyz.kd5ujc.scarab.protocol.{Handshake, LeiosFetch, LeiosNotify, ReferenceBuild}
import scala.concurrent.duration.*

/** Read-only probe of a public Leios relay: handshake, KeepAlive, then LeiosNotify (18) pulls for a
  * fixed time and, for the first few offered endorser blocks, one LeiosFetch (19) block request
  * each. Every raw message is appended to a file as `ms<TAB>protocol<TAB>kind<TAB>hex`.
  *
  * Run, inside the build container:
  * `tools/runMain xyz.kd5ujc.scarab.network.LeiosProbe <host> <port> <magic> <seconds> <outfile>`.
  * Throwaway tool: not part of the node, not run by `check`.
  */
object LeiosProbe extends IOApp:
  // a throwaway probe records what it receives: it checks an announcement's envelope only, as the
  // network module cannot reach the ledger's era decoders (the node's reader is `AnnouncedHeaders`)
  private given LeiosNotify.AnnouncementReader = _ => Right(())

  /** The Leios build's ingress limits, as the node's connections have. */
  private[network] val leios = Mux.Config(ingress = IngressLimits.nodeToNode(ReferenceBuild.Leios))

  private[network] val protocols = Set(Protocols.KeepAlive)

  /** The Leios mini-protocols, which a connection has from version 16 only
    * ([[ToolConnection.Leios]]).
    */
  private[network] val leiosProtocols = Set(Protocols.LeiosNotify, Protocols.LeiosFetch)

  private[network] final case class Tally(counts: Map[String, Int], fetched: Int)

  /** The probe's connection over `bearer`: the Leios build's handshake and limits, KeepAlive, and
    * the Leios mini-protocols where the version agreed has them.
    */
  private[network] def connect(bearer: Bearer[IO], offers: Vector[(Int, Handshake.Data)])(using
      Raise[IO, NetworkError]
  ): Resource[IO, ToolConnection] =
    ToolConnection.resource(
      bearer,
      protocols,
      offers,
      leios,
      Handshake.Suite.LeiosNodeToNode,
      leiosProtocols
    )

  /** How a probe's run ended. */
  private[network] enum Ran:
    /** The version agreed has no Leios mini-protocols, so a run that pulls did not start. */
    case NoLeios(version: Int)

    /** The run took its time: what it received. */
    case Done(tally: Tally)

  def run(args: List[String]): IO[ExitCode] = args match
    case host :: port :: magic :: seconds :: _ :: rest if rest.contains("listen") =>
      listen(host, port.toInt, magic.toLong, seconds.toInt.seconds).as(ExitCode.Success)
    case host :: port :: magic :: seconds :: out :: rest =>
      probe(
        host,
        port.toInt,
        magic.toLong,
        seconds.toInt.seconds,
        Path.of(out),
        rest.contains("ping-only"),
        rest.contains("peras")
      )
        .as(ExitCode.Success)
    case _ => IO.println("usage: LeiosProbe host port magic seconds outfile").as(ExitCode.Error)

  /** What a run that listens heard. */
  private[network] enum Heard derives CanEqual:
    /** The connection was agreed initiator-only: the peer runs no client on it. */
    case Declined

    /** The version agreed has no Leios mini-protocols: the peer runs no LeiosNotify client on it.
      */
    case NoLeios(version: Int)

    /** No message of the peer's LeiosNotify client in the time given. */
    case Silent

    /** The first message of the peer's LeiosNotify client. */
    case Received(first: Observed[LeiosNotify.Message])

  /** Duplex connection that only listens: does the relay start its own LeiosNotify client toward
    * us?
    */
  private def listen(host: String, port: Int, magic: Long, duration: FiniteDuration): IO[Unit] =
    Handle
      .allow[NetworkError] {
        val addr = SocketAddress(Host.fromString(host).get, Port.fromInt(port).get)
        // the Leios build's versions (rc-2026w49: 14 to 17, the Peras flag from 17)
        val offers =
          Vector(14, 15, 16, 17).map(_ -> Handshake.Data(magic, initiatorOnly = false))
        (for
          bearer <- Bearer.tcp[IO](addr, 10.seconds)
          connection <- connect(bearer, offers)
        yield connection).use { connection =>
          IO.println(
            s"duplex handshake: version ${connection.agreed.version} data ${connection.agreed.data}"
          ) *> listening(connection, duration).flatMap {
            case Heard.Declined =>
              IO.println("listen: the peer agreed initiator-only, so it runs no client toward us")
            case Heard.NoLeios(version) =>
              IO.println(s"listen: version $version has no Leios mini-protocols (they run from 16)")
            case Heard.Silent => IO.println("listen: nothing received on 18")
            case Heard.Received(o) =>
              IO.println(s"listen: received on 18: ${o.message} ${o.raw.hex.take(120)}")
          }
        }
      }
      .rescue(e => IO.println(s"ERROR ${e.message}"))

  /** A run that listens on `connection` for `duration`, KeepAlive pinging, for the first message of
    * the peer's LeiosNotify client: at once [[Heard.Declined]] if the connection was agreed
    * initiator-only, where the peer has no client to start, and [[Heard.NoLeios]] if the version
    * agreed has no Leios mini-protocols.
    */
  private[network] def listening(connection: ToolConnection, duration: FiniteDuration)(using
      Raise[IO, NetworkError]
  ): IO[Heard] =
    val mux = connection.mux
    if connection.agreed.data.initiatorOnly then IO.pure(Heard.Declined)
    else if connection.leios == ToolConnection.Leios.Absent then
      IO.pure(Heard.NoLeios(connection.agreed.version))
    else
      for
        ka <- mux.channel(Protocols.KeepAlive, Mux.Role.Initiator)
        n <- mux.channel(Protocols.LeiosNotify, Mux.Role.Responder)
        // the peer's LeiosFetch client may start too; nothing is read from it
        _ <- mux.channel(Protocols.LeiosFetch, Mux.Role.Responder)
        first = n.recvPrefix(2500000)(bytes =>
          LeiosDecode.result(LeiosNotify.decodePrefix(LeiosNotify.State.Idle, bytes), bytes)
        )
        heard <- KeepAliveClient.background[IO](ka, mux).use { _ =>
          IO.race(IO.sleep(duration), first).map(_.fold(_ => Heard.Silent, Heard.Received(_)))
        }
      yield heard

  private def probe(
      host: String,
      port: Int,
      magic: Long,
      duration: FiniteDuration,
      out: Path,
      pingOnly: Boolean,
      peras: Boolean
  ): IO[Unit] =
    Handle
      .allow[NetworkError] {
        val addr = SocketAddress(Host.fromString(host).get, Port.fromInt(port).get)
        val offers = (if peras then Vector(17) else Vector(14, 15, 16, 17)).map(
          _ -> Handshake.Data(magic, initiatorOnly = true, peras = peras)
        )
        val resources =
          for
            bearer <- Bearer.tcp[IO](addr, 10.seconds)
            connection <- connect(bearer, offers)
          yield connection
        resources.use { connection =>
          IO.monotonic.flatMap { start =>
            val log = (protocol: Int, kind: String, hex: String) =>
              IO.monotonic.flatMap { now =>
                val line = s"${(now - start).toMillis}\t$protocol\t$kind\t$hex\n"
                IO.blocking(
                  Files.write(
                    out,
                    line.getBytes(StandardCharsets.UTF_8),
                    StandardOpenOption.CREATE,
                    StandardOpenOption.APPEND
                  )
                ).void
              }
            IO.println(s"handshake: version ${connection.agreed.version}") *>
              session(connection, duration, pingOnly, log).flatMap {
                case Ran.NoLeios(version) =>
                  IO.println(
                    s"version $version has no Leios mini-protocols (they run from 16): " +
                      "nothing to pull; ping-only runs at any version"
                  )
                case Ran.Done(t) =>
                  IO.println(s"done after $duration: ${t.counts}, fetched ${t.fetched}")
              }
          }
        }
      }
      .rescue(e => IO.println(s"ERROR ${e.message}"))

  /** A probe's run over `connection` for `duration`: KeepAlive pings and, unless `pingOnly`,
    * LeiosNotify pulls with a LeiosFetch block request for each of the first three blocks offered,
    * every message received given to `log` as its protocol, kind and hex. Only a run that pulls
    * takes the Leios channels, so under the Leios limits a ping-only run's connection ends with
    * [[NetworkError.UnexpectedIngress]] if the peer sends on one, as the reference's does; the
    * connection's end ends the run with its error. A run that pulls does not start at a version
    * without the Leios mini-protocols ([[Ran.NoLeios]]); a ping-only run runs at any.
    */
  private[network] def session(
      connection: ToolConnection,
      duration: FiniteDuration,
      pingOnly: Boolean,
      log: (Int, String, String) => IO[Unit]
  )(using Raise[IO, NetworkError]): IO[Ran] =
    if !pingOnly && connection.leios == ToolConnection.Leios.Absent then
      IO.pure(Ran.NoLeios(connection.agreed.version))
    else pinging(connection, duration, pingOnly, log).map(Ran.Done(_))

  private def pinging(
      connection: ToolConnection,
      duration: FiniteDuration,
      pingOnly: Boolean,
      log: (Int, String, String) => IO[Unit]
  )(using Raise[IO, NetworkError]): IO[Tally] =
    val mux = connection.mux
    for
      ka <- mux.channel(Protocols.KeepAlive)
      tally <- Ref.of[IO, Tally](Tally(Map.empty, 0))
      count = (k: String) =>
        tally.update(t => t.copy(counts = t.counts.updated(k, t.counts.getOrElse(k, 0) + 1)))
      pullOnce = (notify: LeiosNotifyClient[IO], fetch: LeiosFetchClient[IO]) =>
        notify.requestNext.flatMap { obs =>
          val kind = obs.message match
            case LeiosNotify.Message.Canceled             => "canceled"
            case _: LeiosNotify.Message.BlockAnnouncement => "announcement"
            case _: LeiosNotify.Message.BlockOffer        => "block-offer"
            case _: LeiosNotify.Message.BlockTxsOffer     => "txs-offer"
            case _: LeiosNotify.Message.Votes             => "votes"
            case _                                        => "other"
          for
            _ <- log(Protocols.LeiosNotify, kind, obs.raw.hex)
            _ <- count(kind)
            _ <- IO.println(s"notify: $kind (${obs.raw.size} bytes)")
            _ <- obs.message match
              case LeiosNotify.Message.BlockOffer(point, size) =>
                tally.get.flatMap { t =>
                  if t.fetched >= 3 then IO.unit
                  else
                    tally.update(x => x.copy(fetched = x.fetched + 1)) *>
                      fetch.block(point).flatMap { b =>
                        val k = b.message match
                          case LeiosFetch.Message.Block(bytes) =>
                            s"block(${bytes.size} bytes, offered $size bytes)"
                          case _ => "other"
                        log(Protocols.LeiosFetch, k, b.raw.hex) *> IO.println(
                          s"fetch: $k (${b.raw.size} bytes)"
                        )
                      }
                }
              case _ => IO.unit
          yield ()
        }
      pulls =
        if pingOnly then IO.never[Unit]
        else
          (
            mux.channel(Protocols.LeiosNotify).map(LeiosNotifyClient[IO](_)),
            mux.channel(Protocols.LeiosFetch).map(LeiosFetchClient[IO](_))
          ).flatMapN((notify, fetch) => pullOnce(notify, fetch).foreverM)
      ended = mux.closed.flatMap(_.raise[IO, Unit])
      _ <- KeepAliveClient
        .background[IO](ka, mux)
        .use(_ => IO.race(IO.sleep(duration), IO.race(ended, pulls)).void)
      t <- tally.get
    yield t
end LeiosProbe
