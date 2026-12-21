// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.network

import cats.effect.{Deferred, IO, Outcome, Ref, Resource}
import cats.effect.testkit.TestControl
import cats.syntax.all.*
import fs2.concurrent.SignallingRef
import xyz.kd5ujc.scarab.network.selection.{FetchGsv, Rng}
import xyz.kd5ujc.scarab.protocol.{ChainSyncFixtures, KeepAlive, NtnVersion}
import scala.concurrent.duration.*

import Peers.*

/** The raw KeepAlive round trip of a connection ([[KeepAliveRtt]],
  * [[WarmConnection.keepAliveRtt]]), with the cases of the reference's KeepAlive tests
  * (`Test.Ouroboros.Network.KeepAlive`, ouroboros-network
  * `ouroboros-network/tests/lib/Test/Ouroboros/Network/KeepAlive.hs` 45-272 at b658ab88), each
  * named by the case it ports. The reference's registry is keyed by connection; here each warm
  * connection owns its registration and hands its reader on, so "a registration" is a warm
  * connection's KeepAlive, or a [[KeepAliveRtt.Registration]] alone. Its last case, `unit_legacy`,
  * has no counterpart: Scarab has no client that keeps a GSV without a registration.
  */
class KeepAliveRttSuite extends FailsOnUncaught:

  private val settings = NodeToNode.Settings(
    keepAlive = KeepAliveClient.Settings(
      interval = Duration.Zero,
      cookies = KeepAliveClient.Cookies.Shared(Rng(0x5eedL))
    )
  )

  /** A KeepAlive responder that answers the first `answered` requests and then stays silent,
    * counting every request it receives.
    */
  private def responder(channel: MuxChannel[IO], requests: SignallingRef[IO, Int], answered: Int)(
      using Net
  ): IO[Unit] =
    def lift[A](either: Either[?, A]): IO[A] =
      either.fold(e => IO.raiseError(new AssertionError(s"fixture: $e")), IO.pure)
    def loop(n: Int): IO[Unit] =
      channel
        .recvPrefix(65535)(KeepAlive.decodePrefix(KeepAlive.State.Client, KeepAlive.Role.Client, _))
        .flatMap {
          case KeepAlive.Message.Request(cookie) =>
            requests.update(_ + 1) *>
              (if n < answered then
                 lift(
                   KeepAlive.encode(
                     KeepAlive.State.Server,
                     KeepAlive.Role.Server,
                     KeepAlive.Message.Response(cookie)
                   )
                 ).flatMap(channel.send) *> loop(n + 1)
               else IO.never)
          case _ => IO.unit
        }
    loop(0)

  /** A message of the responder's side. */
  private def answer(message: KeepAlive.Message): IO[xyz.kd5ujc.scarab.codec.Bytes] =
    KeepAlive
      .encode(KeepAlive.State.Server, KeepAlive.Role.Server, message)
      .fold(e => IO.raiseError(new AssertionError(s"fixture: $e")), IO.pure)

  /** The next request the responder receives on `channel`. */
  private def request(channel: MuxChannel[IO])(using Net): IO[KeepAlive.Cookie] =
    channel
      .recvPrefix(65535)(KeepAlive.decodePrefix(KeepAlive.State.Client, KeepAlive.Role.Client, _))
      .flatMap {
        case KeepAlive.Message.Request(cookie) => IO.pure(cookie)
        case other => IO.raiseError(new AssertionError(s"fixture: $other"))
      }

  /** A multiplexer that only hears of a mini-protocol's failure, telling `reported` and then
    * holding the report until `released`.
    */
  private def reporting(
      reported: Deferred[IO, NetworkError],
      released: Deferred[IO, Unit]
  ): Mux[IO] =
    new Mux[IO]:
      def installApplication(initiators: Set[Int], responders: Set[Int])(using Net) = IO.unit
      def awaitResponderActivity(using Net) = IO.never[Unit]
      def channel(protocol: Int)(using Net) = IO.never[MuxChannel[IO]]
      def channel(protocol: Int, role: Mux.Role)(using Net) = IO.never[MuxChannel[IO]]
      def closed = IO.never[NetworkError]
      def failure = IO.pure(None)
      def abort(reason: NetworkError) = IO.unit
      override def miniProtocolFailed(protocol: Int, role: Mux.Role, error: NetworkError) =
        reported.complete(error) *> released.get

  /** A warm connection to a responder that answers `answered` requests. */
  private def warm(answered: Int, requests: SignallingRef[IO, Int])(using
      Net
  ): Resource[IO, WarmConnection[IO, xyz.kd5ujc.scarab.codec.Bytes, Unit]] =
    linked(Set(Protocols.KeepAlive)).flatMap { (client, server) =>
      Resource
        .eval(server.channel(Protocols.KeepAlive))
        .flatMap(channel => responder(channel, requests, answered).background)
        .flatMap(_ =>
          NodeToNode.warm(
            client,
            Mux.Role.Initiator,
            NtnVersion.LatestReleased.number,
            ChainSyncFixtures.rawItem,
            settings
          )
        )
    }

  // --- unit_initialAbsence (KeepAlive.hs 117-127) and unit_pendingProbe (243-258) ---

  test("raw RTT is absent before the first success, and an outstanding probe publishes none"):
    typed {
      for
        requests <- SignallingRef[IO].of(0)
        (during, reader) <- warm(0, requests).use { connection =>
          requests.waitUntil(_ >= 1) *>
            connection.keepAliveRtt.read.map(_ -> connection.keepAliveRtt)
        }
        after <- reader.read
      yield (during, after)
    }.map(result => assertEquals(result, Right((None, None))))

  // --- unit_publication (KeepAlive.hs 129-148) ---

  test("raw RTT and its completion time publish together with the GSV"):
    typed {
      for
        requests <- SignallingRef[IO].of(0)
        started <- IO.monotonic
        (sample, gsv, seen) <- warm(1, requests).use { connection =>
          // the second request follows the first exchange's sample, which the client publishes
          // before it asks again
          requests.waitUntil(_ >= 2) *>
            (
              connection.keepAliveRtt.read,
              connection.fetchPerformance.sequence,
              IO.monotonic
            ).tupled
        }
      yield (started, sample, gsv, seen)
    }.map {
      case Right((started, Some(rtt), Some(gsv), seen)) =>
        assert(started <= rtt.completedAt - rtt.duration, s"$started $rtt")
        assert(rtt.completedAt <= seen, s"$rtt $seen")
        assertNotEquals(gsv, FetchGsv.default)
      case other => fail(s"no sample: $other")
    }

  test("the raw RTT is the virtual time from the request's start to its response, exactly"):
    // on the virtual clock: the request is made at 0 and answered 7 ms later
    val delay = 7.millis
    for
      gate <- Deferred[IO, Unit]
      control <- TestControl.execute(
        typed {
          linked(Set(Protocols.KeepAlive)).use { (client, server) =>
            for
              sample <- Deferred[IO, KeepAliveRtt]
              channel <- client.channel(Protocols.KeepAlive)
              serverChannel <- server.channel(Protocols.KeepAlive)
              registration = KeepAliveRtt.Registration.resource[IO]
              read <- registration.use { registration =>
                KeepAliveClient
                  .controlled(
                    channel,
                    client,
                    KeepAliveClient.Settings(interval = 10.seconds),
                    Some(rtt => registration.sampled(rtt, identity) *> sample.complete(rtt).void),
                    registration.retire,
                    _ => IO.unit,
                    IO.pure(ProtocolResults.Control.Continue),
                    IO.never
                  )
                  .surround(
                    request(serverChannel).flatMap(cookie =>
                      gate.get *> answer(KeepAlive.Message.Response(cookie))
                        .flatMap(serverChannel.send)
                    ) *> sample.get *> registration.reader.read
                  )
              }
            yield read
          }
        }
      )
      _ <- control.tick
      _ <- control.advanceAndTick(delay)
      _ <- gate.complete(())
      _ <- control.tickAll
      result <- control.results
    yield assertEquals(
      result,
      Some(
        Outcome.Succeeded[cats.Id, Throwable, Either[NetworkError, Option[KeepAliveRtt]]](
          Right(Some(KeepAliveRtt(delay, delay)))
        )
      )
    )

  // --- unit_latestRaw (KeepAlive.hs 150-163) ---

  test("the latest raw RTT stays independent of GSV smoothing"):
    def gsvOf(rtt: KeepAliveRtt): FetchGsv.PeerGsv => FetchGsv.PeerGsv =
      val end = BigInt(rtt.completedAt.toNanos) * 1000
      FetchGsv.fromSample(end - BigInt(rtt.duration.toNanos) * 1000, end).update
    val first = KeepAliveRtt(100.millis, 1100.millis)
    val second = KeepAliveRtt(300.millis, 1400.millis)
    KeepAliveRtt.Registration
      .resource[IO]
      .use { registration =>
        registration.sampled(first, gsvOf(first)) *> registration.sampled(second, gsvOf(second)) *>
          (registration.reader.read, registration.gsv).tupled
      }
      .map { (sample, gsv) =>
        assertEquals(sample, Some(second))
        val smoothed = gsvOf(second)(gsvOf(first)(FetchGsv.default))
        assertEquals(gsv, smoothed)
        assertNotEquals(smoothed, gsvOf(second)(FetchGsv.default))
      }

  // --- unit_reacquire (KeepAlive.hs 165-180) ---

  test("reader reacquisition preserves the live registration's sample"):
    KeepAliveRtt.Registration
      .resource[IO]
      .use { registration =>
        val first = registration.reader
        for
          _ <- registration.sampled(KeepAliveRtt(100.millis, 100.millis), identity)
          second = registration.reader
          cached <- second.read
          _ <- registration.sampled(KeepAliveRtt(200.millis, 300.millis), identity)
          currentFirst <- first.read
          currentSecond <- second.read
        yield (cached, currentFirst, currentSecond)
      }
      .map(result =>
        assertEquals(
          result,
          (
            Some(KeepAliveRtt(100.millis, 100.millis)),
            Some(KeepAliveRtt(200.millis, 300.millis)),
            Some(KeepAliveRtt(200.millis, 300.millis))
          )
        )
      )

  // --- unit_reconnect (KeepAlive.hs 182-201) ---

  test("a new registration cannot revive an old reader"):
    val registration = KeepAliveRtt.Registration.resource[IO]
    for
      oldReader <- registration.use { r =>
        r.sampled(KeepAliveRtt(100.millis, 100.millis), identity).as(r.reader)
      }
      retired <- oldReader.read
      result <- registration.use { r =>
        for
          initial <- r.reader.read
          _ <- r.sampled(KeepAliveRtt(200.millis, 1300.millis), identity)
          old <- oldReader.read
          current <- r.reader.read
        yield (retired, initial, old, current)
      }
      // a retired registration stays retired, whatever is published to it afterwards
      late <- registration.use(r =>
        r.retire *> r.sampled(KeepAliveRtt(1.second, 2.seconds), identity) *> r.reader.read
      )
    yield
      assertEquals(result, (None, None, None, Some(KeepAliveRtt(200.millis, 1300.millis))))
      assertEquals(late, None)

  // --- unit_terminatedResponse (KeepAlive.hs 203-222) ---

  test("a response after Terminate ends the client at once"):
    TestControl
      .executeEmbed(
        typed {
          linked(Set(Protocols.KeepAlive)).use { (client, server) =>
            for
              control <- Ref[IO].of(ProtocolResults.Control.Continue)
              terminated <- Deferred[IO, Unit]
              outcome <- Deferred[IO, Either[NetworkError, Unit]]
              requested <- Deferred[IO, Unit]
              channel <- client.channel(Protocols.KeepAlive)
              serverChannel <- server.channel(Protocols.KeepAlive)
              decode = (bytes: xyz.kd5ujc.scarab.codec.Bytes) =>
                KeepAlive.decodePrefix(KeepAlive.State.Client, KeepAlive.Role.Client, bytes)
              elapsed <- KeepAliveClient
                .controlled(
                  channel,
                  client,
                  KeepAliveClient.Settings(interval = 10.seconds),
                  None,
                  IO.unit,
                  outcome.complete(_).void,
                  control.get,
                  terminated.get
                )
                .surround(
                  for
                    request <- serverChannel.recvPrefix(65535)(decode)
                    cookie <- request match
                      case KeepAlive.Message.Request(cookie) => IO.pure(cookie)
                      case other => IO.raiseError(new AssertionError(s"request $other"))
                    _ <- requested.complete(())
                    _ <- control.set(ProtocolResults.Control.Terminate) *> terminated.complete(())
                    answeredAt <- IO.monotonic
                    bytes <- KeepAlive
                      .encode(
                        KeepAlive.State.Server,
                        KeepAlive.Role.Server,
                        KeepAlive.Message.Response(cookie)
                      )
                      .fold(e => IO.raiseError(new AssertionError(s"$e")), IO.pure)
                    _ <- serverChannel.send(bytes)
                    done <- serverChannel.recvPrefix(65535)(decode)
                    ended <- outcome.get
                    endedAt <- IO.monotonic
                  yield (done, ended, endedAt - answeredAt)
                )
            yield elapsed
          }
        }
      )
      .map(result =>
        assertEquals(result, Right((KeepAlive.Message.Done, Right(()), Duration.Zero)))
      )

  // --- unit_cancellation (KeepAlive.hs 224-241) ---

  test("cancellation retires readers"):
    typed {
      for
        requests <- SignallingRef[IO].of(0)
        (before, reader) <- warm(1, requests).use { connection =>
          requests.waitUntil(_ >= 2) *>
            connection.keepAliveRtt.read.map(_ -> connection.keepAliveRtt)
        }
        after <- reader.read
      yield (before.isDefined, after)
    }.map(result => assertEquals(result, Right((true, None))))

  // --- the client's own end (docs/keepalive-rtt.md, "Connection lifetime", at b658ab88) ---

  test("a client that ends retires its reader at once, while the connection is held"):
    typed {
      for
        requests <- SignallingRef[IO].of(0)
        result <- warm(Int.MaxValue, requests).use { connection =>
          for
            _ <- requests.waitUntil(_ >= 2)
            before <- connection.keepAliveRtt.read
            _ <- connection.applications.terminateAll
            _ <- connection.applications.awaitAll(Set(ProtocolResults.Temperature.Established))
            after <- connection.keepAliveRtt.read
          yield (before.isDefined, after)
        }
      yield result
    }.map(result => assertEquals(result, Right((true, None))))

  test("a failed client retires its reader before the connection hears of the failure"):
    typed {
      linked(Set(Protocols.KeepAlive)).use { (client, server) =>
        for
          reported <- Deferred[IO, NetworkError]
          released <- Deferred[IO, Unit]
          sampled <- Deferred[IO, Unit]
          channel <- client.channel(Protocols.KeepAlive)
          serverChannel <- server.channel(Protocols.KeepAlive)
          result <- KeepAliveRtt.Registration.resource[IO].use { registration =>
            KeepAliveClient
              .controlled(
                channel,
                reporting(reported, released),
                settings.keepAlive,
                Some(rtt => registration.sampled(rtt, identity) *> sampled.complete(()).void),
                registration.retire,
                _ => IO.unit,
                IO.pure(ProtocolResults.Control.Continue),
                IO.never
              )
              .surround(
                for
                  first <- request(serverChannel)
                  _ <- answer(KeepAlive.Message.Response(first)).flatMap(serverChannel.send)
                  _ <- sampled.get
                  before <- registration.reader.read
                  // the second answer carries the wrong cookie: the client fails
                  second <- request(serverChannel)
                  wrong <- IO.fromEither(
                    KeepAlive.Cookie.from(second.value ^ 1).leftMap(e => new AssertionError(s"$e"))
                  )
                  _ <- answer(KeepAlive.Message.Response(wrong)).flatMap(serverChannel.send)
                  error <- reported.get
                  // the connection's report of the failure is held here
                  after <- registration.reader.read
                yield (before.isDefined, error, after)
              )
          }
        yield result
      }
    }.map {
      case Right((true, NetworkError.IllegalTransition(Protocols.KeepAlive, _), None)) => ()
      case other => fail(s"unexpected $other")
    }
