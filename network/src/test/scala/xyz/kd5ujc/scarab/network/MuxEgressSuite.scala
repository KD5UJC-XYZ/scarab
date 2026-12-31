// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.network

import cats.effect.{Deferred, IO, Outcome, Ref, Resource}
import cats.effect.testkit.TestControl
import cats.syntax.all.*
import fs2.{Chunk, Stream}
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.network.egress.{EgressGrants, EgressLane, NegotiatedEgress}
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.protocol.{Mux as WireMux, ReferenceBuild}

class MuxEgressSuite extends FailsOnUncaught:
  private def hex(value: String): Bytes = Bytes.fromHex(value).fold(e => fail(e.message), identity)
  private def frame(bytes: Chunk[Byte]): WireMux.Sdu =
    WireMux.decode(Bytes.wrap(bytes.toArray)).fold(e => fail(e.message), identity)
  private def finished[A](clock: TestControl[A]): IO[A] = clock.results.map {
    case Some(Outcome.Succeeded(value)) => value
    case other                          => fail(s"controlled work did not succeed: $other")
  }

  private def transport(writeBytes: Chunk[Byte] => IO[Unit]): Bearer[IO] = new Bearer[IO]:
    def reads = Stream.never[IO]
    def close = IO.unit
    def write(bytes: Chunk[Byte]) = writeBytes(bytes)

  private def scheduling(before: EgressLane => IO[Unit], after: (EgressLane, Int) => IO[Unit]) =
    val grants = new EgressGrants[IO]:
      def beforeWrite(
          lane: EgressLane,
          bytes: Int,
          protocols: Map[Int, Int],
          waited: FiniteDuration,
          wrote: FiniteDuration
      ) = before(lane)
      def afterWrite(lane: EgressLane, bytes: Int, completed: FiniteDuration) = after(lane, bytes)
    Mux.Scheduling(
      grants,
      (protocol, _) =>
        if protocol == Protocols.KeepAlive then EgressLane.Direct else EgressLane.Scheduled,
      sliceEnabled = false
    )

  test("W49 timestamps and times each write after the preceding batch releases the bearer") {
    for
      entered <- Deferred[IO, Unit]
      release <- Deferred[IO, Unit]
      waiting <- Deferred[IO, Unit]
      actual <- Deferred[IO, WireMux.Sdu]
      policy = scheduling(
        lane => waiting.complete(()).void.whenA(lane == EgressLane.Direct),
        (_, _) => IO.unit
      )
      bearer = transport { bytes =>
        if bytes.size > WireMux.HeaderBytes + 1 then entered.complete(()) *> release.get
        else actual.complete(frame(bytes)).void
      }
      clock <- TestControl.execute(Peers.typed {
        Mux
          .resource(bearer, Set(2, Protocols.KeepAlive), Mux.Config(sduSize = 1), Some(policy))
          .use { mux =>
            for
              bulk <- mux.channel(2)
              direct <- mux.channel(Protocols.KeepAlive)
              _ <- bulk.send(hex("0102")) *> entered.get
              _ <- direct.send(hex("03")) *> direct.drain(direct.flush)
            yield ()
          }
      })
      _ <- clock.tick
      queued <- waiting.tryGet
      _ <- IO(assertEquals(queued, Some(())))
      _ <- clock.advanceAndTick(31.seconds)
      _ <- release.complete(()) *> clock.tickAll
      result <- finished(clock)
      sent <- actual.tryGet
    yield
      assertEquals(result, Right(()))
      assertEquals(
        sent.map(sdu => (sdu.timestamp, sdu.payload)),
        Some((31.seconds.toMicros, hex("03")))
      )
  }

  test("W49 direct completion records a successful write before retirement cancels the lane") {
    for
      entered <- Deferred[IO, Int]
      release <- Deferred[IO, Unit]
      charged <- Deferred[IO, Int]
      policy = scheduling(
        _ => IO.unit,
        (_, n) => entered.complete(n) *> release.get *> charged.complete(n).void
      )
      clock <- TestControl.execute(Peers.typed {
        Mux
          .resource(transport(_ => IO.unit), Set(Protocols.KeepAlive), scheduling = Some(policy))
          .use { mux =>
            mux.channel(Protocols.KeepAlive).flatMap(_.send(hex("01"))) *> entered.get.void
          }
      })
      _ <- clock.tick
      blocked <- clock.results
      started <- entered.tryGet
      _ <- IO { assertEquals(started, Some(9)); assertEquals(blocked, None) }
      _ <- release.complete(()) *> clock.tickAll
      result <- finished(clock)
      bytes <- charged.tryGet
    yield
      assertEquals(result, Right(()))
      assertEquals(bytes, Some(9))
  }

  test("cancelling a parked BlockFetch Done withdraws it and leaves the client usable") {
    for
      busy <- Deferred[IO, Unit]
      release <- Deferred[IO, Unit]
      cancel <- Deferred[IO, Unit]
      withdrawn <- Deferred[IO, Boolean]
      writes <- Ref.of[IO, Vector[Bytes]](Vector.empty)
      clock <- TestControl.execute(Peers.typed {
        val pipe =
          transport(b => writes.update(_ :+ frame(b).payload) *> busy.complete(()) *> release.get)
        Mux.resource(pipe, Set(Protocols.BlockFetch), Mux.Config(egressBufferBytes = 1)).use {
          mux =>
            mux.channel(Protocols.BlockFetch).flatMap { ch =>
              BlockFetchClient.resource(ch, mux.abort).use { client =>
                for
                  _ <- ch.send(hex("01")) *> busy.get
                  terminal <- Peers.typed(client.done).start
                  _ <- cancel.get *> terminal.cancel
                  outcome <- terminal.join
                  idle <- client.idle
                  _ <- withdrawn.complete(idle && outcome.isCanceled)
                  _ <- release.get *> client.done *> ch.flush
                yield ()
              }
            }
        }
      })
      _ <- clock.tick
      entered <- busy.tryGet
      _ <- IO(assertEquals(entered, Some(()))) *> cancel.complete(()) *> clock.tick
      usable <- withdrawn.tryGet
      _ <- IO(assertEquals(usable, Some(true))) *> release.complete(()) *> clock.tickAll
      result <- finished(clock)
      sent <- writes.get
    yield
      assertEquals(result, Right(()))
      assertEquals(sent, Vector(hex("01"), hex("8101")))
  }

  private def pauseAdmissionWake(
      channel: MuxChannel[IO],
      firstRead: Deferred[IO, Unit],
      paused: Deferred[IO, Unit]
  ): MuxChannel[IO] =
    new Peers.ForwardingChannel(channel):
      override private[network] def sendTracked(message: Bytes, admitted: Deferred[IO, Unit])(using
          cats.mtl.Raise[IO, NetworkError]
      ): IO[Unit] =
        val receipt = new Deferred[IO, Unit]:
          // Hold the parked sender after the writer signals, before the sender can resume.
          // Cancellation cleanup can still observe that the grant won.
          def get = firstRead.complete(()).flatMap {
            case true  => admitted.get *> paused.complete(()) *> IO.never[Unit]
            case false => admitted.get
          }
          def tryGet = admitted.tryGet
          def complete(value: Unit) = admitted.complete(value)
        channel.sendTracked(message, receipt)

  for (parked, pauseWake) <- List((false, false), (true, false), (true, true)) do
    test(
      s"cancelling a BlockFetch terminal drain preserves the admitted Done, initially parked=$parked, pause admission wake=$pauseWake"
    ) {
      for
        first <- Deferred[IO, Unit]
        releaseFirst <- Deferred[IO, Unit]
        held <- Deferred[IO, Unit]
        release <- Deferred[IO, Unit]
        waitStarted <- Deferred[IO, Unit]
        wakePaused <- Deferred[IO, Unit]
        cancel <- Deferred[IO, Unit]
        settled <- Deferred[IO, Boolean]
        clock <- TestControl.execute(Peers.typed {
          Mux
            .resource(
              transport(bytes =>
                if bytes.size == WireMux.HeaderBytes + 1 && bytes.last.contains(0x11.toByte) then
                  first.complete(()) *> releaseFirst.get
                else held.complete(()) *> release.get
              ),
              Set(Protocols.BlockFetch),
              Mux.Config(egressBufferBytes = 1),
              scheduling = Some(Mux.Unscheduled(Duration.Zero))
            )
            .use { mux =>
              mux.channel(Protocols.BlockFetch).flatMap { ch =>
                val observed =
                  if pauseWake then pauseAdmissionWake(ch, waitStarted, wakePaused) else ch
                BlockFetchClient.resource(observed, mux.abort).use { client =>
                  for
                    _ <- (ch.send(hex("11")) *> first.get *> ch.send(hex("22"))).whenA(parked)
                    terminal <- Peers
                      .typed(client.done)
                      .guaranteeCase(o => settled.complete(o.isCanceled).void)
                      .start
                    _ <- cancel.get
                    idle <- client.idle
                    _ <- terminal.cancel
                    outcome <- terminal.join
                    _ <- IO(
                      assert(
                        !idle,
                        "admission must make the client terminal before the sender resumes"
                      )
                    )
                    rejected <- Peers.typed(client.requestRange(Peers.point(1), Peers.point(1)))
                    _ <- release.complete(())
                  yield outcome.isCanceled -> rejected
                }
              }
            }
        })
        _ <- clock.tick
        blocked <- first.tryGet
        waiting <- waitStarted.tryGet
        _ <- IO {
          assertEquals(blocked.isDefined, parked); assertEquals(waiting.isDefined, pauseWake)
        }
        _ <- releaseFirst.complete(()) *> clock.tick
        writing <- held.tryGet
        paused <- wakePaused.tryGet
        returned <- settled.tryGet
        _ <- IO {
          assertEquals(writing, Some(())); assertEquals(paused.isDefined, pauseWake);
          assertEquals(returned, None)
        }
        _ <- cancel.complete(()) *> clock.tickAll
        outcome <- finished(clock)
      yield assertEquals(
        outcome,
        Right(
          true -> Left(
            NetworkError.IllegalTransition(
              Protocols.BlockFetch,
              xyz.kd5ujc.scarab.protocol.ProtocolError.BlockFetchIsTerminal
            )
          )
        )
      )
    }

  test("W49 KeepAlive retires after its own Done while another protocol is held for credit") {
    def run = for
      parked <- Deferred[IO, Unit]
      release <- Deferred[IO, Unit]
      wire <- Ref.of[IO, Vector[Int]](Vector.empty)
      policy = scheduling(
        lane => (parked.complete(()) *> release.get).whenA(lane == EgressLane.Scheduled),
        (_, _) => IO.unit
      )
      result <- Peers.typed {
        Mux
          .resource(
            transport(b => wire.update(_ :+ frame(b).protocol)),
            Set(2, Protocols.KeepAlive),
            scheduling = Some(policy)
          )
          .use { mux =>
            for
              bulk <- mux.channel(2)
              keep <- mux.channel(Protocols.KeepAlive).flatMap(KeepAliveClient[IO](_))
              _ <- bulk.send(hex("31")) *> parked.get
              _ <- keep.done
              seen <- wire.get
              _ <- release.complete(()) *> bulk.flush
              all <- wire.get
            yield (seen, all)
          }
      }
    yield assertEquals(result, Right((Vector(Protocols.KeepAlive), Vector(Protocols.KeepAlive, 2))))
    TestControl.executeEmbed(run)
  }

  test(
    "two directions sharing one W49 writer drain independently after their held bytes are written"
  ) {
    val client = MuxEgress.Lane(2, Mux.Role.Initiator)
    val server = MuxEgress.Lane(2, Mux.Role.Responder)
    for
      out <- MuxEgress.create[IO](64, 1)
      clientWriting <- Deferred[IO, Unit]
      releaseClient <- Deferred[IO, Unit]
      clientDrained <- Deferred[IO, Unit]
      serverWriting <- Deferred[IO, Unit]
      releaseServer <- Deferred[IO, Unit]
      clock <- TestControl.execute {
        for
          _ <- out.send(client.protocol, client.role, hex("01"), IO.never[Unit])
          _ <- out.send(server.protocol, server.role, hex("02"), IO.never[Unit])
          _ <- out
            .runBatches(9) { parts =>
              val write =
                if parts.map(_.lane) == Vector(client) then
                  clientWriting.complete(()) *> releaseClient.get
                else serverWriting.complete(()) *> releaseServer.get
              write.as(Right(()))
            }
            .background
            .use { _ =>
              out.drain(client) *> clientDrained.complete(()) *> out.drain(server)
            }
        yield ()
      }
      _ <- clock.tick
      held <- clientWriting.tryGet
      before <- clientDrained.tryGet
      _ <- releaseClient.complete(()) *> clock.tick
      own <- clientDrained.tryGet
      other <- serverWriting.tryGet
      blocked <- clock.results
      _ <- releaseServer.complete(()) *> clock.tickAll
      _ <- finished(clock)
    yield
      assertEquals(held, Some(()))
      assertEquals(before, None)
      assertEquals(own, Some(()))
      assertEquals(other, Some(()))
      assertEquals(blocked, None)
  }

  test("W49 without a budget polls one writer and combines queued SDUs in one batch") {
    for
      first <- Deferred[IO, Unit]
      batches <- Ref.of[IO, Vector[Int]](Vector.empty)
      resumed <- Deferred[IO, Unit]
      writer <- NegotiatedEgress.prepare[IO](NegotiatedEgress.Unscheduled(100.millis))
      muxRun = Peers.typed {
        Mux
          .resource(
            transport(b => batches.update(_ :+ b.size) *> first.complete(()).void),
            Set(2, 3),
            Mux.Config(sduSize = 1),
            Some(writer.scheduling)
          )
          .use { mux =>
            for
              a <- mux.channel(2)
              b <- mux.channel(3)
              _ <- a.send(hex("01")) *> first.get *> resumed.get
              _ <- a.send(hex("02")) *> b.send(hex("03")) *> b.drain(b.flush)
            yield ()
          }
      }
      clock <- TestControl.execute(muxRun)
      _ <- clock.tick *> resumed.complete(()) *> clock.tick
      before <- batches.get
      _ <- clock.advanceAndTick(99.millis)
      waiting <- batches.get
      _ <- clock.advanceAndTick(1.millis)
      result <- finished(clock)
      after <- batches.get
    yield
      assertEquals(result, Right(()))
      assertEquals(before, Vector(9))
      assertEquals(waiting, Vector(9))
      assertEquals(after, Vector(9, 18))
  }

  test(
    "a batch writer without an interval batches what is queued and never waits; one SDU a write"
  ) {
    // the sizes written while the first write is held and once it is released, no time passing
    def written(scheduling: Option[Mux.BatchPolicy[IO]]): IO[Vector[Int]] =
      for
        first <- Deferred[IO, Unit]
        release <- Deferred[IO, Unit]
        sizes <- Ref.of[IO, Vector[Int]](Vector.empty)
        clock <- TestControl.execute(Peers.typed {
          Mux
            .resource(
              transport(b => sizes.update(_ :+ b.size) *> first.complete(()) *> release.get),
              Set(2, 3),
              Mux.Config(sduSize = 1),
              scheduling
            )
            .use { mux =>
              for
                a <- mux.channel(2)
                b <- mux.channel(3)
                _ <- a.send(hex("01")) *> first.get
                _ <- a.send(hex("02")) *> b.send(hex("03"))
                _ <- release.complete(()) *> b.flush
              yield ()
            }
        })
        _ <- clock.tick
        result <- finished(clock)
        seen <- sizes.get
      yield
        assertEquals(result, Right(()))
        seen
    (written(Some(Mux.Unscheduled(Duration.Zero))), written(None)).mapN((batched, ordinary) =>
      assertEquals(batched, Vector(9, 18))
      assertEquals(ordinary, Vector(9, 9, 9))
    )
  }

  test("a run ends once its last fragment is taken under 11.2, and once it is written elsewhere") {
    // whether the run has ended while the write of its last message is held, and once it is not
    def ended(build: ReferenceBuild, role: Mux.Role): IO[(Boolean, Boolean)] =
      for
        writing <- Deferred[IO, Unit]
        release <- Deferred[IO, Unit]
        settled <- Deferred[IO, Either[NetworkError, Unit]]
        clock <- TestControl.execute(Peers.typed {
          Mux
            .resource(
              transport(_ => writing.complete(()) *> release.get),
              Set(Protocols.KeepAlive),
              Mux.Config(role = role, ingress = IngressLimits.nodeToNode(build)),
              Some(Mux.Unscheduled(Duration.Zero))
            )
            .use(mux =>
              for
                c <- mux.channel(Protocols.KeepAlive)
                _ <- c.send(hex("01")) *> writing.get
                _ <- Peers.typed(c.drain(c.flush)).flatMap(settled.complete)
              yield ()
            )
        })
        _ <- clock.tick
        held <- settled.tryGet
        _ <- release.complete(()) *> clock.tick
        written <- settled.tryGet
        result <- finished(clock)
      yield
        assertEquals(result, Right(()))
        assertEquals(written, Some(Right(())), s"${build.name} $role")
        (held.isDefined, written.isDefined)
    // an initiator starts eagerly and a responder on demand: their runs end alike
    (ReferenceBuild.values.toVector, Mux.Role.values.toVector).tupled.traverse_((build, role) =>
      val taken = build match
        case ReferenceBuild.Release11_2                                                     => true
        case ReferenceBuild.Release11_1 | ReferenceBuild.Leios | ReferenceBuild.Release12_0 => false
      ended(build, role).map(assertEquals(_, (taken, true), s"${build.name} $role"))
    )
  }

  test("messages granted together during batch extraction share the next SDU and its charge") {
    for
      writing <- Deferred[IO, Unit]
      resume <- Deferred[IO, Unit]
      batches <- Ref.of[IO, Vector[Vector[Bytes]]](Vector.empty)
      charges <- Ref.of[IO, Vector[Int]](Vector.empty)
      held = transport { bytes =>
        val frames = WireMux.Decoder
          .create()
          .flatMap(_.feed(Bytes.wrap(bytes.toArray)))
          .fold(error => fail(error.message), _._2.map(_.payload))
        batches.update(_ :+ frames) *> writing.complete(()) *> resume.get
      }
      policy = scheduling(_ => IO.unit, (_, size) => charges.update(_ :+ size))
      clock <- TestControl.execute(Peers.typed {
        Mux.resource(held, Set(2), Mux.Config(egressBufferBytes = 2), Some(policy)).use { mux =>
          for
            channel <- mux.channel(2)
            _ <- channel.send(hex("00")) *> writing.get
            _ <- channel.send(hex("1122"))
            _ <- (
              Peers.typed(channel.send(hex("fe"))),
              Peers.typed(channel.send(hex("fe")))
            ).parTupled
            _ <- channel.drain(channel.flush)
          yield ()
        }
      })
      _ <- clock.tick
      initial <- batches.get
      _ <- IO(assertEquals(initial, Vector(Vector(hex("00")))))
      _ <- resume.complete(()) *> clock.tickAll
      result <- finished(clock)
      written <- batches.get
      charged <- charges.get
    yield
      assertEquals(result, Right(()))
      assertEquals(written, Vector(Vector(hex("00")), Vector(hex("1122"), hex("fefe"))))
      assertEquals(charged, Vector(9, 20))
  }

  test("W49 admits another message while the extracted batch still holds its flush fence"):
    for
      out <- MuxEgress.create[IO](1, 1)
      entered <- Deferred[IO, Unit]
      complete <- Deferred[IO, Unit]
      flushed <- Deferred[IO, Unit]
      _ <- out.send(2, Mux.Role.Initiator, hex("01"), IO.never[Unit])
      _ <- out
        .runBatches(9)(_ => entered.complete(()) *> complete.get.as(Right(())))
        .background
        .use { _ =>
          for
            _ <- entered.get
            _ <- out.send(2, Mux.Role.Initiator, hex("02"), IO.never[Unit])
            _ <- (out.flush *> flushed.complete(())).background.use { _ =>
              for
                before <- flushed.tryGet
                _ <- IO(assertEquals(before, None))
                _ <- complete.complete(())
                _ <- flushed.get
              yield ()
            }
          yield ()
        }
    yield ()

  test("SDU turns preserve duplex FIFO and a global flush fence excludes later traffic"):
    for
      entered <- Deferred[IO, Unit]
      first <- Deferred[IO, Unit]
      allowLate <- Deferred[IO, Unit]
      lastPrior <- Deferred[IO, Unit]
      lateEntered <- Deferred[IO, Unit]
      last <- Deferred[IO, Unit]
      snapshot <- Deferred[IO, Vector[WireMux.Sdu]]
      trace <- Ref.of[IO, Vector[WireMux.Sdu]](Vector.empty)
      bearer = new Bearer[IO]:
        def reads = Stream.never[IO]
        def close = IO.unit
        def write(bytes: Chunk[Byte]) =
          val sdu = frame(bytes)
          val wait = sdu.payload match
            case p if p == hex("0001") => entered.complete(()).void *> first.get
            case p if p == hex("0607") => lastPrior.get
            case p if p == hex("0c0d") => lateEntered.complete(()).void *> last.get
            case _                     => IO.unit
          wait *> trace.update(_ :+ sdu)
      clock <- TestControl.execute(Peers.typed {
        Mux
          .resource(
            bearer,
            Set(2, 3),
            Mux.Config(duplex = true, sduSize = 2, egressBufferBytes = 64)
          )
          .use { mux =>
            for
              bulk <- mux.channel(2)
              control <- mux.channel(3)
              duplex <- mux.channel(2, Mux.Role.Responder)
              _ <- bulk.send(hex("000102030405"))
              _ <- entered.get
              _ <- bulk.send(hex("0607"))
              _ <- control.send(hex("0809"))
              _ <- duplex.send(hex("0a0b"))
              result <- Resource
                .make((control.flush *> trace.get.flatMap(snapshot.complete)).start)(_.cancel)
                .use { fence =>
                  for
                    _ <- allowLate.get
                    _ <- control.send(hex("0c0d"))
                    _ <- fence.joinWithNever
                    _ <- control.flush
                    written <- trace.get
                  yield written
                }
            yield result
          }
      })
      _ <- Resource
        .make(IO.pure(clock))(_ =>
          first.complete(()).void *> allowLate.complete(()).void *> lastPrior
            .complete(())
            .void *> last.complete(()).void *> clock.tickAll
        )
        .use { c =>
          for
            // Quiescence puts flush in the inbox while the first SDU is still blocked.
            _ <- c.tick
            _ <- allowLate.complete(()) *> c.tick
            _ <- first.complete(()) *> c.tick
            early <- snapshot.tryGet
            prematureLate <- lateEntered.tryGet
            _ <- IO {
              assertEquals(early, None, "the last pre-fence message has not finished writing")
              assertEquals(
                prematureLate,
                None,
                "post-fence bytes cannot pass its unfinished prefix"
              )
            }
            _ <- lastPrior.complete(()) *> c.tick
            observed <- snapshot.tryGet
            late <- lateEntered.tryGet
            _ <- IO {
              val expected = Vector(
                (2, WireMux.Direction.Initiator, hex("0001")),
                (2, WireMux.Direction.Initiator, hex("0203")),
                (3, WireMux.Direction.Initiator, hex("0809")),
                (2, WireMux.Direction.Responder, hex("0a0b")),
                (2, WireMux.Direction.Initiator, hex("0405")),
                (2, WireMux.Direction.Initiator, hex("0607"))
              )
              assertEquals(
                observed.map(_.map(s => (s.protocol, s.direction, s.payload))),
                Some(expected)
              )
              assertEquals(late, Some(()), "flush completed without waiting for later traffic")
            }
            _ <- last.complete(()) *> c.tickAll
            result <- finished(c)
            _ <- IO(assertEquals(result.map(_.lastOption.map(_.payload)), Right(Some(hex("0c0d")))))
          yield ()
        }
    yield ()

  test(
    "a lane budget is soft, per lane and released per SDU; cancelled waiters neither send nor leak"
  ):
    for
      entered <- Deferred[IO, Unit]
      first <- Deferred[IO, Unit]
      second <- Deferred[IO, Unit]
      cancel <- Deferred[IO, Unit]
      cancelled <- Deferred[IO, Unit]
      replacement <- Deferred[IO, Unit]
      otherLane <- Deferred[IO, Unit]
      trace <- Ref.of[IO, Vector[WireMux.Sdu]](Vector.empty)
      bearer = new Bearer[IO]:
        def reads = Stream.never[IO]
        def close = IO.unit
        def write(bytes: Chunk[Byte]) =
          val sdu = frame(bytes)
          val wait = sdu.payload match
            case p if p == hex("0001") => entered.complete(()).void *> first.get
            case p if p == hex("0203") => second.get
            case _                     => IO.unit
          wait *> trace.update(_ :+ sdu)
      clock <- TestControl.execute(Peers.typed {
        Mux
          .resource(bearer, Set(2, 3), Mux.Config(sduSize = 2, egressBufferBytes = 4))
          .use { mux =>
            for
              bulk <- mux.channel(2)
              control <- mux.channel(3)
              // six bytes on an empty lane: the soft limit admits one message past it
              _ <- bulk.send(hex("000102030405"))
              _ <- entered.get
              waiting <- Peers.typed(bulk.send(hex("0607"))).start
              _ <- cancel.get *> waiting.cancel *> cancelled.complete(())
              // another lane is not held back by the full one
              _ <- control.send(hex("0a0b")) *> otherLane.complete(())
              _ <- Peers.typed(bulk.send(hex("0809")) *> replacement.complete(()).void).start
              _ <- replacement.get
              _ <- bulk.flush
              written <- trace.get
            yield written
          }
      })
      _ <- Resource
        .make(IO.pure(clock))(_ =>
          first.complete(()).void *> second.complete(()).void *> cancel
            .complete(())
            .void *> clock.tickAll
        )
        .use { c =>
          for
            _ <- c.tick
            _ <- cancel.complete(()) *> c.tick
            stopped <- cancelled.tryGet
            other <- otherLane.tryGet
            before <- replacement.tryGet
            _ <- first.complete(()) *> c.tick
            partly <- replacement.tryGet
            _ <- IO {
              assertEquals(stopped, Some(()))
              assertEquals(other, Some(()))
              assertEquals(before, None)
              assertEquals(partly, None, "four bytes are still buffered after one SDU")
            }
            _ <- second.complete(()) *> c.tickAll
            admitted <- replacement.tryGet
            result <- finished(c)
            _ <- IO {
              assertEquals(
                admitted,
                Some(()),
                "the lane drained below its limit after the second SDU"
              )
              val written = result.fold(e => fail(e.message), identity)
              assertEquals(
                written.filter(_.protocol == 2).foldLeft(Bytes.empty)(_ ++ _.payload),
                hex("0001020304050809")
              )
              assertEquals(written.filter(_.protocol == 3).map(_.payload), Vector(hex("0a0b")))
            }
          yield ()
        }
    yield ()

  test(
    "a non-positive lane budget is rejected instead of constructing an outbox that admits nothing"
  ):
    IO.defer(MuxEgress.create[IO](-1L, 2)).attempt.map {
      case Left(_: IllegalArgumentException) => ()
      case other                             => fail(s"expected the budget rejection: $other")
    }
