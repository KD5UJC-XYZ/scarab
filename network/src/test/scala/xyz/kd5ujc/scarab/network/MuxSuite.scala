// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.network

import cats.effect.{Deferred, IO, Ref, Resource}
import cats.syntax.all.*
import cats.mtl.Handle
import fs2.Chunk
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.protocol.ChainSync.DecodeResult
import xyz.kd5ujc.scarab.protocol.Mux as WireMux
import xyz.kd5ujc.scarab.protocol.ReferenceBuild
import munit.{CatsEffectSuite, ScalaCheckSuite}
import org.scalacheck.{Gen, Prop}
import org.scalacheck.Prop.forAll
import scala.concurrent.duration.*

import Peers.*

class MuxSuite extends FailsOnUncaught with ScalaCheckSuite:
  override def scalaCheckTestParameters =
    super.scalaCheckTestParameters.withMinSuccessfulTests(40)

  /** Decode exactly `n` bytes: the shape of a message whose length is known to both sides. */
  private def exactly(n: Int)(bytes: Bytes): DecodeResult[Bytes] =
    if bytes.size >= n then DecodeResult.Decoded(Bytes(bytes.value.take(n)), n)
    else DecodeResult.NeedMore

  private def payload(n: Int, seed: Int = 7): Bytes =
    Bytes(Vector.tabulate(n)(i => ((i * 31 + seed) & 0xff).toByte))

  test("messages are routed to their mini-protocol channel"):
    typed {
      linked().use { (client, server) =>
        for
          c2 <- client.channel(2)
          c3 <- client.channel(3)
          s2 <- server.channel(2)
          s3 <- server.channel(3)
          _ <- c3.send(payload(5, 3))
          _ <- c2.send(payload(7, 2))
          at2 <- s2.recvPrefix(1000)(exactly(7))
          at3 <- s3.recvPrefix(1000)(exactly(5))
          _ <- s2.send(payload(4, 9))
          back <- c2.recvPrefix(1000)(exactly(4))
        yield (at2, at3, back)
      }
    }.map(r => assertEquals(r, Right((payload(7, 2), payload(5, 3), payload(4, 9)))))

  test("a message larger than one SDU is split and reassembled"):
    typed {
      linked(
        client = Mux.Config(sduSize = 100),
        server = Mux.Config(role = Mux.Role.Responder, sduSize = 100)
      ).use { (client, server) =>
        for
          c <- client.channel(2)
          s <- server.channel(2)
          _ <- c.send(payload(1050))
          got <- s.recvPrefix(5000)(exactly(1050))
        yield got
      }
    }.map(r => assertEquals(r, Right(payload(1050))))

  test("the default send size is the reference socket bearer's 12288 bytes (Bearer.hs:86)"):
    typed {
      Bearer.inMemory[IO]().flatMap { (ours, raw) =>
        Mux.resource(ours, Set(2)).use { mux =>
          for
            c <- mux.channel(2)
            _ <- c.send(payload(30000))
            bytes <- raw.reads.take(30000 + 3 * WireMux.HeaderBytes).compile.to(Chunk)
          yield
            def frames(rest: Bytes, sizes: Vector[Int]): Vector[Int] =
              rest.bigEndian(6, 2).map(_.toInt) match
                case None => sizes
                case Some(length) =>
                  frames(Bytes(rest.value.drop(WireMux.HeaderBytes + length)), sizes :+ length)
            frames(Bytes(bytes.toVector), Vector.empty)
        }
      }
    }.map(r => assertEquals(r, Right(Vector(12288, 12288, 5424))))

  test("an SDU of the full 65535 bytes is accepted on read although the send size is smaller"):
    typed {
      linked(
        client = Mux.Config(sduSize = 65535),
        server = Mux.Config(role = Mux.Role.Responder)
      ).use { (client, server) =>
        for
          c <- client.channel(2)
          s <- server.channel(2)
          _ <- c.send(payload(65535))
          got <- s.recvPrefix(65535)(exactly(65535))
        yield got
      }
    }.map(r => assertEquals(r, Right(payload(65535))))

  test("a send size above the accepted SDU size is a setup error"):
    typed {
      Bearer.inMemory[IO]().flatMap { (ours, _) =>
        Mux
          .resource(ours, Set(2), Mux.Config(sduSize = 65536))
          .use(_ => IO.unit)
      }
    }.map(r =>
      assertEquals(r, Left(NetworkError.MuxSetup(WireMux.Error.InvalidPayloadLimit(65536))))
    )

  test("the initiator sends with the mode bit clear and a valid 32-bit timestamp"):
    typed {
      Bearer.inMemory[IO]().flatMap { (ours, raw) =>
        Mux.resource(ours, Set(2)).use { mux =>
          for
            c <- mux.channel(2)
            _ <- c.send(payload(10))
            bytes <- raw.reads.take(18).compile.to(Chunk)
          yield WireMux.decode(Bytes(bytes.toVector)).map(sdu => (sdu, bytes(4) & 0x80))
        }
      }
    }.map {
      case Right(Right((sdu, modeBit))) =>
        assertEquals(sdu.direction, WireMux.Direction.Initiator)
        assertEquals(modeBit, 0)
        assertEquals(sdu.protocol, 2)
        assertEquals(sdu.payload, payload(10))
      case other => fail(s"unexpected $other")
    }

  test("responses arrive with the mode bit set"):
    typed {
      Bearer.inMemory[IO]().flatMap { (ours, raw) =>
        Mux.resource(ours, Set(2)).use { mux =>
          for
            c <- mux.channel(2)
            sdu = WireMux.Sdu(5L, 2, WireMux.Direction.Responder, payload(6))
            encoded <- IO.fromEither(WireMux.encode(sdu).leftMap(e => new Exception(e.message)))
            _ <- raw.write(Chunk.array(encoded.toArray))
            got <- c.recvPrefix(100)(exactly(6))
          yield (got, encoded.value(4) & 0x80)
        }
      }
    }.map(r => assertEquals(r, Right((payload(6), 0x80))))

  property("any payload segmented at any SDU size reassembles exactly"):
    forAll(Gen.choose(1, 4000), Gen.choose(1, 500), Gen.choose(0, 255)) { (size, sdu, seed) =>
      val message = payload(size, seed)
      val result = typed {
        linked(
          client = Mux.Config(sduSize = sdu),
          server = Mux.Config(role = Mux.Role.Responder, sduSize = sdu)
        ).use { (client, server) =>
          for
            c <- client.channel(3)
            s <- server.channel(3)
            _ <- c.send(message)
            got <- s.recvPrefix(10000)(exactly(size))
          yield got
        }
      }.unsafeRunSync()
      Prop(result == Right(message))
    }

  test("a peer with more unread bytes queued than the limit ends the connection, typed"):
    typed {
      val limit = 100L
      linked(
        client = Mux.Config(sduSize = 10),
        server = Mux.Config(
          role = Mux.Role.Responder,
          sduSize = 10,
          ingress = IngressLimits.Ingress.symmetric(_ => limit)
        )
      ).use { (client, server) =>
        for
          c <- client.channel(2)
          s <- server.channel(2)
          // 40 messages of 10 bytes and nobody reads: the queue fills to the limit and no further
          _ <- (1 to 40).toList.traverse_(_ => c.send(payload(10)).attempt)
          reason <- server.closed.timeout(5.seconds)
          // what is queued is what the limit allowed, not what was sent
          readable <- (1 to 40).toList
            .traverse(_ => s.recvPrefix(100)(exactly(10)).attempt)
            .map(_.count(_.isRight))
          afterwards <- s.recvPrefix(100)(exactly(10)).attempt
        yield (reason, readable, afterwards.isLeft)
      }
    }.map {
      case Right((NetworkError.IngressLimit(protocol, bytes), readable, ended)) =>
        assertEquals(protocol, 2)
        assert(bytes > 100L && bytes <= 110L, s"overrun at $bytes bytes")
        assertEquals(readable, 10)
        assert(ended)
      case other => fail(s"unexpected $other")
    }

  test("one-byte SDUs queued unread are read back as the bytes that were sent"):
    // the bytes do not repeat every 256, so chunks read out of order would not compare equal
    val bytes = 8000
    val sent = Bytes(Vector.tabulate(bytes)(i => ((i * 31 + i / 256 * 101) & 0xff).toByte))
    typed {
      linked(
        client = Mux.Config(sduSize = 1),
        server = Mux.Config(
          role = Mux.Role.Responder,
          sduSize = 1,
          ingress = IngressLimits.Ingress.symmetric(_ => bytes.toLong)
        )
      ).use { (client, server) =>
        for
          c <- client.channel(2)
          s <- server.channel(2)
          _ <- c.send(sent)
          _ <- c.flush
          first <- s.recvPrefix(bytes)(exactly(1000))
          rest <- s.recvPrefix(bytes)(exactly(bytes - 1000))
        yield first ++ rest
      }
    }.map(r => assertEquals(r, Right(sent)))

  test("a slow consumer slows a producer that keeps to the protocol's window"):
    // The protocol, not the queue, holds a peer back: it may have 5 messages (50 bytes, half the
    // limit) unread at a time, a credit the consumer returns as it reads. Each time the consumer
    // has read a message, and before it returns the credit, every fiber runs until it blocks: the
    // producer is then exactly the window ahead (until it has sent all), and the queue never
    // overruns.
    val messages = 200
    Settled { settle =>
      typed {
        linked(
          client = Mux.Config(sduSize = 10),
          server = Mux.Config(
            role = Mux.Role.Responder,
            sduSize = 10,
            ingress = IngressLimits.Ingress.symmetric(_ => 100L)
          )
        ).use { (client, server) =>
          for
            c <- client.channel(2)
            s <- server.channel(2)
            credit <- cats.effect.std.Semaphore[IO](5)
            sent <- Ref.of[IO, Int](0)
            producer <- typed(
              (1 to messages).toList
                .traverse_(_ => credit.acquire *> c.send(payload(10)) *> sent.update(_ + 1))
            ).start
            ahead <- (1 to messages).toList.traverse { read =>
              s.recvPrefix(100)(exactly(10)) *> settle *> sent.get.map(_ - read) <* credit.release
            }
            _ <- producer.joinWithNever.flatMap(Fibers.land(_))
          yield ahead
        }
      }
    }.map {
      case Right(ahead) =>
        // the producer holds the credits of the 4 messages after the one just read
        assertEquals(ahead, (1 to messages).toList.map(read => (read + 4).min(messages) - read))
      case Left(e) => fail(e.message)
    }

  test("a sender waits for room in the lane budget while the bearer is not read"):
    Settled { settle =>
      typed {
        Bearer.inMemory[IO](1).flatMap { (ours, _) =>
          Mux
            .resource(ours, Set(2), Mux.Config(sduSize = 10, egressBufferBytes = 20))
            .use { mux =>
              for
                c <- mux.channel(2)
                written <- cats.effect.Ref.of[IO, Int](0)
                sender <- typed(
                  (1 to 200).toList.traverse_(_ => c.send(payload(10)) *> written.update(_ + 1))
                ).start
                // the sender has done all it can with nobody reading
                _ <- settle
                sent <- written.get
                _ <- sender.cancel
              yield sent
            }
        }
      }
    }.map {
      case Right(sent) => assert(sent < 200, s"all $sent sends completed with nobody reading")
      case Left(e)     => fail(e.message)
    }

  test("messages already delivered are read before a closed bearer is reported"):
    Settled { settle =>
      typed {
        linked().use { (client, server) =>
          for
            c <- client.channel(2)
            s <- server.channel(2)
            _ <- c.send(payload(5))
            // the message is delivered to the server's queue
            _ <- settle
            _ <- server.abort(NetworkError.BearerClosed(NetworkError.Closure.Aborted))
            first <- s.recvPrefix(100)(exactly(5)).attempt
          yield first.isRight
        }
      }
    }.map(r => assertEquals(r, Right(true)))

  test(
    "a queued SDU that would overflow the receive buffer waits until the complete message is delivered"
  ):
    val config = Mux.Config.nodeToClient.copy(
      role = Mux.Role.Initiator,
      sduSize = 1000,
      receiveBufferLimit = 6500
    )
    Settled { settle =>
      typed {
        Bearer.inMemory[IO]().flatMap { (a, b) =>
          (
            Mux.resource(a, Set(2), config),
            Mux.resource(b, Set(2), config.copy(role = Mux.Role.Responder))
          ).tupled.use { (client, server) =>
            for
              c <- client.channel(2)
              s <- server.channel(2)
              // Both messages are queued before the receiver reads: it holds the first complete
              // (5000 bytes) and the next SDU (1000 bytes) would still fit, the one after would not.
              _ <- c.send(payload(5000, 1))
              _ <- c.send(payload(3000, 2))
              _ <- settle
              first <- s.recvPrefix(10000)(exactly(5000))
              second <- s.recvPrefix(10000)(exactly(3000))
            yield (first, second)
          }
        }
      }
    }.map {
      case Right((first, second)) =>
        assertEquals(first, payload(5000, 1))
        assertEquals(second, payload(3000, 2))
      case Left(e) => fail(s"unexpected $e")
    }

  test("pending receives raise BearerClosed when the peer closes the bearer"):
    Settled { settle =>
      typed {
        Bearer.inMemory[IO]().flatMap { (ours, raw) =>
          Mux.resource(ours, Set(2)).use { mux =>
            for
              c <- mux.channel(2)
              // the receive runs in a fiber of its own scope, and its result is raised again here
              // (ADR 0017). Raised through this test's `Handle` from the started fiber, it was a
              // failure the runtime reported whenever the fiber ended before its join (#735). The
              // join follows the fiber's end: its finalizer has run, and every fiber has then run
              // until it blocks.
              ended <- cats.effect.Deferred[IO, Unit]
              pending <- typed(c.recvPrefix(100)(exactly(1)))
                .guarantee(ended.complete(()).void)
                .start
              // the receive waits on its empty queue
              _ <- settle
              _ <- raw.close
              _ <- ended.get *> settle
              _ <- pending.joinWithNever.flatMap(Fibers.land(_))
            yield ()
          }
        }
      }
    }.map {
      case Left(NetworkError.BearerClosed(reason)) =>
        assertEquals(reason, NetworkError.Closure.PeerClosed)
      case other => fail(s"unexpected $other")
    }

  test("sends after the bearer closed raise BearerClosed"):
    typed {
      Bearer.inMemory[IO]().flatMap { (ours, raw) =>
        Mux.resource(ours, Set(2)).use { mux =>
          for
            c <- mux.channel(2)
            _ <- raw.close
            _ <- mux.closed
            _ <- c.send(payload(3))
          yield ()
        }
      }
    }.map(r => assert(r.left.exists(_.isInstanceOf[NetworkError.BearerClosed]), r.toString))

  test("a truncated frame at end of input is reported"):
    typed {
      Bearer.inMemory[IO]().flatMap { (ours, raw) =>
        Mux.resource(ours, Set(2)).use { mux =>
          raw.write(
            Chunk.array(Array[Byte](0, 0, 0, 0, -128, 2, 0, 9, 1))
          ) *> raw.close *> mux.closed
        }
      }
    }.map(r => assertEquals(r, Right(NetworkError.Framing(WireMux.Error.TruncatedPayload(9, 1)))))

  test("data on an unregistered mini-protocol or with the wrong mode bit closes the bearer"):
    def sduBytes(protocol: Int, direction: WireMux.Direction) =
      IO.fromEither(
        WireMux
          .encode(WireMux.Sdu(0, protocol, direction, payload(3)))
          .leftMap(e => new Exception(e.message))
      )
    typed {
      for
        unknown <- Bearer.inMemory[IO]().flatMap { (ours, raw) =>
          Mux.resource(ours, Set(2)).use { mux =>
            sduBytes(9, WireMux.Direction.Responder)
              .flatMap(b => raw.write(Chunk.array(b.toArray))) *> mux.closed
          }
        }
        wrongMode <- Bearer.inMemory[IO]().flatMap { (ours, raw) =>
          Mux.resource(ours, Set(2)).use { mux =>
            sduBytes(2, WireMux.Direction.Initiator)
              .flatMap(b => raw.write(Chunk.array(b.toArray))) *> mux.closed
          }
        }
      yield (unknown, wrongMode)
    }.map {
      case Right((unknown, wrongMode)) =>
        assertEquals(
          unknown,
          NetworkError.IllegalTransition(9, NetworkError.RuntimeViolation.UnexpectedProtocol(9))
        )
        assertEquals(
          wrongMode,
          NetworkError.IllegalTransition(2, NetworkError.RuntimeViolation.WrongModeBit)
        )
      case Left(e) => fail(e.message)
    }

  test("invalid local SDU limits preserve a setup cause through the caller's scope"):
    typed {
      Bearer.inMemory[IO]().flatMap { (ours, _) =>
        Mux.resource(ours, Set(2), Mux.Config(maxSduPayload = 0)).use(_ => IO.unit)
      }
    }.map(r => assertEquals(r, Left(NetworkError.MuxSetup(WireMux.Error.InvalidPayloadLimit(0)))))

  test("empty and oversized messages are refused before any egress bytes are written"):
    val profiles = Vector(Mux.Config(), Mux.Config(maxMessageBytes = 3000000))
    profiles.traverse_ { config =>
      Vector(0, config.maxMessageBytes + 1).traverse_ { size =>
        for
          writes <- cats.effect.Ref.of[IO, Int](0)
          result <- typed {
            Bearer.inMemory[IO]().flatMap { (ours, _) =>
              val observing = new Bearer[IO]:
                def reads = ours.reads
                def close = ours.close
                def write(bytes: Chunk[Byte]) = writes.update(_ + 1) *> ours.write(bytes)
              Mux.resource(observing, Set(2), config).use { mux =>
                mux.channel(2).flatMap(_.send(payload(size)))
              }
            }
          }
          count <- writes.get
        yield
          assertEquals(
            result,
            Left(
              NetworkError.IllegalTransition(
                2,
                NetworkError.RuntimeViolation.OutgoingMessageSize(size, config.maxMessageBytes)
              )
            )
          )
          assertEquals(count, 0, s"rejected $size-byte message must not reach the bearer")
      }
    }

  test("a zero-length peer frame retains its rejected length and configured limit"):
    typed {
      Bearer.inMemory[IO]().flatMap { (ours, raw) =>
        Mux.resource(ours, Set(2)).use { mux =>
          raw.write(Chunk.array(Array[Byte](0, 0, 0, 0, -128, 2, 0, 0))) *> mux.closed
        }
      }
    }.map(r =>
      assertEquals(r, Right(NetworkError.Framing(WireMux.Error.PayloadLengthOutOfRange(0, 65535))))
    )

  test("an oversized ingress is a typed error"):
    typed {
      linked().use { (client, server) =>
        for
          c <- client.channel(2)
          s <- server.channel(2)
          _ <- c.send(payload(400))
          _ <- s.recvPrefix(100)(exactly(401))
        yield ()
      }
    }.map(r => assert(r.left.exists(_.isInstanceOf[NetworkError.IngressLimit]), r.toString))

  test("channel lookup fails for a protocol that was not registered"):
    typed(linked(protocols = Set(2)).use((client, _) => client.channel(5)).void)
      .map(r => assert(r.left.exists(_.isInstanceOf[NetworkError.IllegalTransition]), r.toString))

  for
    writing <- List(false, true)
    unexpected <- List(false, true)
  do
    test(s"mux ${
        if writing then "writer" else "reader"
      } preserves ${if unexpected then "defect" else "transport closure"}") {
      val cause =
        if unexpected then new IllegalStateException("injected")
        else new java.io.IOException("closed")
      Deferred[IO, Unit]
        .flatMap { failWrite =>
          val bearer = new Bearer[IO]:
            def reads = if writing then fs2.Stream.never[IO] else fs2.Stream.raiseError[IO](cause)
            def write(bytes: Chunk[Byte]) = failWrite.get *> IO.raiseError[Unit](cause)
            def close = IO.unit
          typed {
            Mux.resource(bearer, Set(2)).use { mux =>
              for
                channel <- mux.channel(2)
                // Let send finish queue admission before the writer reports the injected failure.
                _ <- channel.send(Bytes(Vector(0.toByte))).whenA(writing)
                _ <- failWrite.complete(())
                reason <- mux.closed
                // once the connection is closed, a caller's send fails with the same reason (#264)
                after <- typed(channel.send(Bytes(Vector(1.toByte))))
              yield (reason, after)
            }
          }
        }
        .map {
          case Right((reason, after)) =>
            assertEquals(after, Left(reason))
            reason match
              // the reader's exception is the connection's (issue 463); the writer's stays a defect
              case NetworkError.BearerDefect(found) if unexpected && !writing =>
                assert(found eq cause)
              case NetworkError.Defect(found) if unexpected && writing => assert(found eq cause)
              case NetworkError.BearerClosed(NetworkError.Closure.Transport(_, found))
                  if !unexpected =>
                assert(found eq cause)
              case other => fail(s"unexpected $other")
          case other => fail(s"unexpected $other")
        }
    }

  test("a payload queued as the connection closes is delivered before the closure (#389)"):
    val last = Bytes(Vector(0x81.toByte, 0x02.toByte))
    val ended = NetworkError.BearerClosed(NetworkError.Closure.PeerClosed)
    (
      Ref.of[IO, Vector[Bytes]](Vector.empty),
      Ref.of[IO, Option[NetworkError]](None),
      Ref.of[IO, Int](0)
    ).tupled.flatMap { (queue, closure, looks) =>
      // The reader runs between the channel's first look at its queue and its look at the
      // closure: it queues the last SDU of a clean shutdown, then records the end of the bearer.
      val reader = queue.update(_ :+ last) *> closure.set(Some(ended))
      val tryTake = looks.getAndUpdate(_ + 1).flatMap { look =>
        queue.modify(q => (q.drop(1), q.headOption)) <* reader.whenA(look == 0)
      }
      for
        first <- Mux.queuedOrClosed(tryTake, closure.get)
        second <- Mux.queuedOrClosed(tryTake, closure.get)
      yield
        assertEquals(first, Some(Right(last)))
        assertEquals(second, Some(Left(ended)))
    }

  test("a receive already waiting gets the payload the peer sent just before closing (#389)"):
    val last = Bytes(Vector(0x81.toByte, 0x02.toByte))
    val frame = WireMux
      .encode(WireMux.Sdu(0, 2, WireMux.Direction.Responder, last))
      .fold(error => fail(error.message), identity)
    // The receive waits on its empty queue before the SDU arrives. The reader then queues the SDU
    // and records the end of the bearer at once. Each seed orders the reader, the closure and the
    // waiting receive differently, and replays that order on every run.
    (1 to 200).toList.traverse_ { n =>
      val seed = java.util.Base64.getEncoder.encodeToString(n.toString.getBytes)
      Settled
        .seeded(seed) { settle =>
          typed {
            Bearer.inMemory[IO]().flatMap { (ours, raw) =>
              Mux.resource(ours, Set(2)).use { mux =>
                for
                  channel <- mux.channel(2)
                  waiting <- typed(channel.recvPrefix(10)(exactly(2))).start
                  _ <- settle
                  _ <- raw.write(Chunk.array(frame.toArray)) *> raw.close
                  received <- waiting.joinWithNever
                yield received
              }
            }
          }
        }
        .map(result => assertEquals(result, Right(Right(last)), s"seed $n"))
    }

  // A send either queues its message and returns, or queues nothing and raises the closure: the
  // caller learns what happened to the message. In UpstreamMuxLifecycleSuite a server's last
  // response was queued, written and read by the client, whose clean close then reached the server
  // before the send had returned; the send raised `PeerClosed` and the server never read the
  // client's last message (#389). Each seed orders the send, the closure and the writer
  // differently, and replays that order on every run; the seeds reach both outcomes.
  for parked <- Vector(false, true) do
    val where = if parked then "parked on its lane's budget" else "admitted at once"
    test(s"a send $where raises the closure only when it queued nothing (#389)"):
      val first = Bytes(Vector(0x01.toByte))
      val last = Bytes(Vector(0x81.toByte, 0x02.toByte))
      val reason = NetworkError.BearerClosed(NetworkError.Closure.PeerClosed)
      (1 to 200).toList
        .traverse { n =>
          val seed = java.util.Base64.getEncoder.encodeToString(n.toString.getBytes)
          Settled
            .seeded(seed) { settle =>
              typed {
                for
                  gate <- Deferred[IO, Unit]
                  written <- Ref.of[IO, Vector[Bytes]](Vector.empty)
                  bearer = new Bearer[IO]:
                    def reads = fs2.Stream.never[IO]
                    def write(bytes: Chunk[Byte]) =
                      gate.get *> WireMux
                        .decode(Bytes.wrap(bytes.toArray))
                        .fold(e => IO.raiseError(new AssertionError(e.message)), IO.pure)
                        .flatMap(sdu => written.update(_ :+ sdu.payload))
                    def close = IO.unit
                  result <- Mux.resource(bearer, Set(2), Mux.Config(egressBufferBytes = 1)).use {
                    mux =>
                      for
                        channel <- mux.channel(2)
                        outcome <-
                          if parked then
                            for
                              // the lane holds its whole budget until the writer has written
                              // `first`, so the send waits for the writer to admit it
                              _ <- channel.send(first)
                              outcome <- Resource
                                .make(typed(channel.send(last)).start)(_.cancel)
                                .use { sending =>
                                  settle *>
                                    (gate.complete(()).void, mux.abort(reason)).parTupled *>
                                    sending.joinWithNever
                                }
                            yield outcome
                          else
                            gate.complete(()) *>
                              (typed(channel.send(last)), mux.abort(reason)).parTupled.map(_._1)
                        _ <- settle
                        sent <- written.get
                      yield (outcome, sent)
                  }
                yield result
              }
            }
            .map {
              case Right((Right(()), sent)) =>
                assertEquals(
                  sent,
                  Vector(first).filter(_ => parked) :+ last,
                  s"seed $n: the send returned, so its message is queued"
                )
                true
              case Right((Left(raised), sent)) =>
                assertEquals(raised, reason, s"seed $n")
                assertEquals(
                  sent,
                  Vector(first).filter(_ => parked),
                  s"seed $n: the send raised the closure, so its message is not queued"
                )
                false
              case Left(error) => fail(s"seed $n: $error")
            }
        }
        .map(returned =>
          assertEquals(returned.toSet, Set(true, false), "the seeds reach a send of each outcome")
        )

  for
    protocol <- Vector(Protocols.Handshake, 99)
    direction <- Vector(WireMux.Direction.Initiator, WireMux.Direction.Responder)
  do
    test(
      s"raw handshake input ignores incoming SDU protocol=$protocol and direction=$direction only before activation"
    ) {
      typed {
        Bearer.inMemory[IO]().flatMap { (ours, raw) =>
          Mux.handshakeResource(ours, Set(Protocols.Handshake, 2), Mux.Config()).use { mux =>
            val input = payload(3)
            def sdu(id: Int, dir: WireMux.Direction) = WireMux
              .encode(WireMux.Sdu(0, id, dir, input))
              .fold(error => fail(error.message), identity)
            for
              channel <- mux.channel(Protocols.Handshake)
              _ <- raw.write(Chunk.array(sdu(protocol, direction).toArray))
              decoded <- channel.recvPrefix(3)(exactly(3))
              _ <- mux.installApplication(Set(2), Set.empty)
              _ <- raw.write(Chunk.array(sdu(2, WireMux.Direction.Initiator).toArray))
              closed <- mux.closed
            yield
              assertEquals(decoded, input)
              assertEquals(
                closed,
                NetworkError.IllegalTransition(2, NetworkError.RuntimeViolation.WrongModeBit)
              )
          }
        }
      }.map(result => assertEquals(result, Right(())))
    }

  test("a raw handshake SDU of the wire's maximum is read whole under framed accounting"):
    typed {
      Bearer.inMemory[IO]().flatMap { (ours, raw) =>
        val config = Mux.Config(ingress = IngressLimits.nodeToNode(ReferenceBuild.Release11_2))
        Mux.handshakeResource(ours, Set(Protocols.Handshake), config).use { mux =>
          val input = payload(65535)
          val sdu = WireMux
            .encode(WireMux.Sdu(0, Protocols.Handshake, WireMux.Direction.Initiator, input))
            .fold(error => fail(error.message), identity)
          for
            channel <- mux.channel(Protocols.Handshake)
            _ <- raw.write(Chunk.array(sdu.toArray))
            decoded <- channel.recvPrefix(65535)(exactly(65535))
          yield assertEquals(decoded, input)
        }
      }
    }.map(result => assertEquals(result, Right(())))

  /** A mux whose initiators `idle` governs, fed raw SDUs from the peer's responder. */
  private def idleMux[A](idle: IngressLimits.IdleInitiator)(
      body: (Mux[IO], Bytes => IO[Unit]) => Handle[IO, NetworkError] ?=> IO[A]
  ): IO[Either[NetworkError, A]] =
    typed {
      Bearer.inMemory[IO]().flatMap { (ours, raw) =>
        val config = Mux.Config(ingress =
          IngressLimits.Ingress((_, _) => 100000L, IngressLimits.Accounting.Payload, idle)
        )
        Mux.resource(ours, Set(2), config).use { mux =>
          def reply(input: Bytes) = WireMux
            .encode(WireMux.Sdu(0, 2, WireMux.Direction.Responder, input))
            .fold(error => fail(error.message), bytes => raw.write(Chunk.array(bytes.toArray)))
          body(mux, reply)
        }
      }
    }

  test(
    "data for an initiator that has not sent ends the connection when refused, and is queued else"
  ):
    for
      refused <- idleMux(IngressLimits.IdleInitiator.Refused)((mux, reply) =>
        reply(payload(3)) *> mux.closed
      )
      queued <- idleMux(IngressLimits.IdleInitiator.Queued)((mux, reply) =>
        mux.channel(2).flatMap(c => reply(payload(3)) *> c.recvPrefix(3)(exactly(3)))
      )
    yield
      assertEquals(refused, Right(NetworkError.UnexpectedIngress(2)))
      assertEquals(queued, Right(payload(3)))

  test("an initiator whose channel is taken is running before it sends: its data is queued"):
    idleMux(IngressLimits.IdleInitiator.Refused)((mux, reply) =>
      for
        c <- mux.channel(2)
        _ <- reply(payload(3))
        got <- c.recvPrefix(3)(exactly(3))
        ended <- mux.failure
      yield (got, ended)
    ).map(r => assertEquals(r, Right((payload(3), None))))

  test("a run that ends with bytes unread ends the connection when refused, and not else"):
    def run(idle: IngressLimits.IdleInitiator) = idleMux(idle)((mux, reply) =>
      for
        c <- mux.channel(2)
        _ <- c.send(payload(4))
        _ <- reply(payload(5))
        got <- c.recvPrefix(5)(exactly(3))
        _ <- c.drain(IO.unit)
        ended <- mux.failure
      yield (got, ended)
    )
    for
      refused <- run(IngressLimits.IdleInitiator.Refused)
      queued <- run(IngressLimits.IdleInitiator.Queued)
    yield
      assertEquals(refused, Left(NetworkError.UnexpectedIngress(2)))
      assertEquals(queued, Right((Bytes(payload(5).value.take(3)), None)))

  test(
    "a running initiator cancelled as its connection is torn down leaves the connection's cause"
  ):
    // Scarab's node cancels a running mini-protocol only when its connection is released, which the
    // reference's multiplexer does not count as a kill (6e16532b): a sibling's failure stays the
    // connection's cause under the 11.2 build, and the cancelled run ends cancelled
    typed {
      Bearer.inMemory[IO]().flatMap { (ours, raw) =>
        val config = Mux.Config(ingress =
          IngressLimits.Ingress(
            (_, _) => 100000L,
            IngressLimits.Accounting.Payload,
            IngressLimits.IdleInitiator.Refused
          )
        )
        Mux.resource(ours, Set(2, 3), config).use { mux =>
          // data for protocol 2, whose initiator has not started: the 11.2 demuxer's own failure
          val failure = WireMux
            .encode(WireMux.Sdu(0, 2, WireMux.Direction.Responder, payload(3)))
            .fold(error => fail(error.message), bytes => raw.write(Chunk.array(bytes.toArray)))
          for
            taken <- Deferred[IO, Unit]
            // a run of protocol 3, busy elsewhere than on its channel when the connection ends
            sibling <- (mux.channel(3) *> taken.complete(()) *> IO.never[Unit]).start
            _ <- taken.get
            _ <- failure
            cause <- mux.closed
            _ <- sibling.cancel
            outcome <- sibling.join
            kept <- mux.failure
          yield (cause, outcome.isCanceled, kept)
        }
      }
    }.map(r =>
      assertEquals(
        r,
        Right(
          (NetworkError.UnexpectedIngress(2), true, Some(NetworkError.UnexpectedIngress(2)))
        )
      )
    )

  test("a run that ends with bytes unread after the connection ended reports the mux's own cause"):
    typed {
      Bearer.inMemory[IO]().flatMap { (ours, raw) =>
        val config = Mux.Config(ingress =
          IngressLimits.Ingress(
            (_, _) => 100000L,
            IngressLimits.Accounting.Payload,
            IngressLimits.IdleInitiator.Refused
          )
        )
        Mux.resource(ours, Set(2), config).use { mux =>
          val reply = WireMux
            .encode(WireMux.Sdu(0, 2, WireMux.Direction.Responder, payload(5)))
            .fold(error => fail(error.message), bytes => raw.write(Chunk.array(bytes.toArray)))
          for
            c <- mux.channel(2)
            _ <- c.send(payload(4))
            _ <- reply
            _ <- c.recvPrefix(5)(exactly(3))
            _ <- raw.close
            cause <- mux.closed
            drained <- Handle[IO, NetworkError].attempt(c.drain(IO.unit))
          yield (cause, drained)
        }
      }
    }.map {
      case Right((cause, drained)) =>
        assert(cause.isInstanceOf[NetworkError.BearerClosed], cause.toString)
        assertEquals(drained, Left(cause))
      case other => fail(other.toString)
    }

  test(
    "after a run ends with nothing unread, the initiator's next data ends the connection when refused"
  ):
    for refused <- idleMux(IngressLimits.IdleInitiator.Refused)((mux, reply) =>
        for
          c <- mux.channel(2)
          _ <- c.send(payload(4))
          _ <- reply(payload(3))
          _ <- c.recvPrefix(3)(exactly(3))
          _ <- c.drain(IO.unit)
          _ <- reply(payload(2))
          ended <- mux.closed
        yield ended
      )
    yield assertEquals(refused, Right(NetworkError.UnexpectedIngress(2)))

  test("MuxChannel.recv turns actual byte-limit overruns into IngressLimit and keeps eager Decode"):
    import xyz.kd5ujc.scarab.protocol.{
      ChainSync,
      ProtocolError,
      TxSubmission2,
      TxSubmission2Fixtures
    }
    val id =
      Bytes.fromHex("d36a2619a672494604e11bb447cbcf5231e9f2ba25c2169177edc941bd50ad6c").toOption.get
    val conwayEntry = Bytes.fromHex("82065820" + id.hex).toOption.get
    val overLimit65536 =
      Bytes.fromHex("82029f").toOption.get ++ Vector.fill(1819)(conwayEntry).reduce(_ ++ _) ++
        Bytes.fromHex("82075f" + ("40" * 11) + "5820" + id.hex + "ff").toOption.get
    assertEquals(overLimit65536.size, 65536)
    val dijkstraPad45 = "82075f" + ("40" * 7) + "5820" + id.hex + "ff"
    val exactLimitOpen =
      Bytes.fromHex("82029f").toOption.get ++ Vector.fill(1819)(conwayEntry).reduce(_ ++ _) ++
        Bytes.fromHex(dijkstraPad45 + "82075f").toOption.get
    assertEquals(exactLimitOpen.size, 65535)
    val openChunkBadId = exactLimitOpen ++ Bytes.fromHex("40ff").toOption.get
    assertEquals(openChunkBadId.size, 65537)
    val dijkstraPad46 = "82075f" + ("40" * 8) + "5820" + id.hex + "ff"
    val exactEraBase =
      Bytes.fromHex("82029f").toOption.get ++ Vector.fill(1819)(conwayEntry).reduce(_ ++ _) ++
        Bytes.fromHex(dijkstraPad46).toOption.get
    assertEquals(exactEraBase.size, 65533)
    val overSignedDefiniteId =
      exactEraBase ++ Bytes.fromHex("82065b8000000000000000").toOption.get
    assertEquals(overSignedDefiniteId.size, 65544)
    val maxSignedDefiniteId =
      exactEraBase ++ Bytes.fromHex("82065b7fffffffffffffff").toOption.get
    assertEquals(maxSignedDefiniteId.size, 65544)
    val overSignedChunkId = exactLimitOpen ++ Bytes.fromHex("5b8000000000000000").toOption.get
    assertEquals(overSignedChunkId.size, 65544)
    val maxSignedChunkId = exactLimitOpen ++ Bytes.fromHex("5b7fffffffffffffff").toOption.get
    assertEquals(maxSignedChunkId.size, 65544)
    val laterBadChunkId =
      exactLimitOpen ++ Bytes.fromHex("41aa5b8000000000000000").toOption.get
    assertEquals(laterBadChunkId.size, 65546)
    val decoder = TxSubmission2
      .eraCodec(TxSubmission2Fixtures.structural)
      .muxIncremental(TxSubmission2.State.Idle, ChainSync.Role.Server)
    val txsDecoder = TxSubmission2
      .eraCodec(TxSubmission2Fixtures.structural)
      .muxIncremental(TxSubmission2.State.Txs, ChainSync.Role.Client)
    val eagerHeader10 = Bytes.fromHex("82029f82075a00010000").toOption.get
    def tx(n: Int): Bytes = Bytes(Vector.fill(n)(0.toByte))
    val tx65536 =
      Bytes.fromHex("84a1005a0000fff5").toOption.get ++ tx(65525) ++
        Bytes.fromHex("a0f5f6").toOption.get
    val wrapped65545 = Bytes.fromHex("8206d8185a00010000").toOption.get ++ tx65536
    val tx9276 =
      Bytes.fromHex("84a100592433").toOption.get ++ tx(9267) ++
        Bytes.fromHex("a0f5f6").toOption.get
    val wrapped9283 = Bytes.fromHex("8206d81859243c").toOption.get ++ tx9276
    val replyTxsTagAt2500000 =
      Bytes.fromHex("82039f").toOption.get ++ Vector.fill(38)(wrapped65545).reduce(_ ++ _) ++
        wrapped9283 ++ Bytes.fromHex("8206d818").toOption.get
    assertEquals(replyTxsTagAt2500000.size, 2500000)
    val maxSignedBodyStandAlone =
      Bytes.fromHex("82039f8206d8185b7fffffffffffffff").toOption.get
    val overSignedBodyStandAlone =
      Bytes.fromHex("82039f8206d8185b8000000000000000").toOption.get
    val maxSignedBodyCross =
      replyTxsTagAt2500000 ++ Bytes.fromHex("5b7fffffffffffffff").toOption.get
    val overSignedBodyCross =
      replyTxsTagAt2500000 ++ Bytes.fromHex("5b8000000000000000").toOption.get
    def recvIdle(msg: Bytes): IO[Either[NetworkError, Any]] = typed {
      linked(
        protocols = Set(TxSubmission2.MiniProtocolId),
        client = Mux.Config(sduSize = 65535),
        server = Mux.Config(role = Mux.Role.Responder, sduSize = 65535)
      ).use { (client, server) =>
        for
          c <- client.channel(TxSubmission2.MiniProtocolId)
          s <- server.channel(TxSubmission2.MiniProtocolId)
          _ <- c.send(msg)
          got <- s.recv(TxSubmission2.maxMessageBytes(TxSubmission2.State.Idle))(decoder)
        yield got
      }
    }
    def recvTxs(msg: Bytes): IO[Either[NetworkError, Any]] = typed {
      linked(
        protocols = Set(TxSubmission2.MiniProtocolId),
        client = Mux.Config(sduSize = 65535, maxMessageBytes = 3000000),
        server = Mux.Config(
          role = Mux.Role.Responder,
          sduSize = 65535,
          ingress = IngressLimits.Ingress.symmetric(_ => 3000000L)
        )
      ).use { (client, server) =>
        for
          c <- client.channel(TxSubmission2.MiniProtocolId)
          s <- server.channel(TxSubmission2.MiniProtocolId)
          _ <- c.send(msg)
          got <- s.recv(TxSubmission2.maxMessageBytes(TxSubmission2.State.Txs))(txsDecoder)
        yield got
      }
    }
    for
      over <- recvIdle(overLimit65536)
      openBadId <- recvIdle(openChunkBadId)
      badDefiniteLen <- recvIdle(overSignedDefiniteId)
      maxDefiniteLen <- recvIdle(maxSignedDefiniteId)
      badChunkLen <- recvIdle(overSignedChunkId)
      maxChunkLen <- recvIdle(maxSignedChunkId)
      laterBadChunk <- recvIdle(laterBadChunkId)
      eager <- recvIdle(eagerHeader10)
      maxBody <- recvTxs(maxSignedBodyStandAlone)
      overBody <- recvTxs(overSignedBodyStandAlone)
      maxBodyCross <- recvTxs(maxSignedBodyCross)
      overBodyCross <- recvTxs(overSignedBodyCross)
    yield
      assertEquals(over, Left(NetworkError.IngressLimit(TxSubmission2.MiniProtocolId, 65536)))
      assertEquals(
        openBadId,
        Left(
          NetworkError
            .Decode(TxSubmission2.MiniProtocolId, ProtocolError.TransactionIDMustBe32Bytes(0))
        )
      )
      assertEquals(
        badDefiniteLen,
        Left(
          NetworkError
            .Decode(TxSubmission2.MiniProtocolId, ProtocolError.ExpectedDefiniteByteString)
        )
      )
      assertEquals(
        maxDefiniteLen,
        Left(NetworkError.IngressLimit(TxSubmission2.MiniProtocolId, 65544))
      )
      assertEquals(
        badChunkLen,
        Left(
          NetworkError.Decode(TxSubmission2.MiniProtocolId, ProtocolError.InvalidStringChunk)
        )
      )
      assertEquals(
        maxChunkLen,
        Left(NetworkError.IngressLimit(TxSubmission2.MiniProtocolId, 65544))
      )
      assertEquals(
        laterBadChunk,
        Left(
          NetworkError.Decode(TxSubmission2.MiniProtocolId, ProtocolError.InvalidStringChunk)
        )
      )
      assertEquals(
        eager,
        Left(
          NetworkError.Decode(TxSubmission2.MiniProtocolId, ProtocolError.MessageByteLimitExceeded)
        )
      )
      assertEquals(
        maxBody,
        Left(NetworkError.Decode(TxSubmission2.MiniProtocolId, ProtocolError.StringLimitExceeded))
      )
      assertEquals(
        overBody,
        Left(
          NetworkError
            .Decode(TxSubmission2.MiniProtocolId, ProtocolError.ExpectedDefiniteByteString)
        )
      )
      assertEquals(
        maxBodyCross,
        Left(NetworkError.Decode(TxSubmission2.MiniProtocolId, ProtocolError.StringLimitExceeded))
      )
      assertEquals(
        overBodyCross,
        Left(
          NetworkError
            .Decode(TxSubmission2.MiniProtocolId, ProtocolError.ExpectedDefiniteByteString)
        )
      )

  test("TxSubmission2Runtime.server reports exact consumed bytes for completed ReplyTxs overrun"):
    import xyz.kd5ujc.scarab.protocol.{
      ChainSync,
      ProtocolError,
      TxSubmission2,
      TxSubmission2Fixtures
    }
    def hex(s: String): Bytes = Bytes.fromHex(s).toOption.get
    val id = hex("d36a2619a672494604e11bb447cbcf5231e9f2ba25c2169177edc941bd50ad6c")
    val tx65536 = hex("84a1005a0000fff5") ++ Bytes(Vector.fill(65525)(0.toByte)) ++ hex("a0f5f6")
    val wrapped65545 = hex("8206d8185a00010000") ++ tx65536
    val tx9275 = hex("84a100592432") ++ Bytes(Vector.fill(9266)(0.toByte)) ++ hex("a0f5f6")
    val wrapped9282 = hex("8206d81859243b") ++ tx9275
    val replyTxsCrossWithTrailing =
      hex("82039f") ++ Vector.fill(38)(wrapped65545).reduce(_ ++ _) ++ wrapped9282 ++ hex(
        "8206d8184584a0a0f5f6ff00"
      )
    assertEquals(replyTxsCrossWithTrailing.size, 2500007)
    val eraCodec = TxSubmission2.eraCodec(TxSubmission2Fixtures.structural)
    val sink = new TxSubmission2Runtime.Sink[IO, TxSubmission2.EraTxId, TxSubmission2.EraTx]:
      def known(tid: TxSubmission2.EraTxId): IO[Boolean] = IO.pure(false)
      def submit(reply: TxSubmission2Runtime.Reply[TxSubmission2.EraTx])(using
          cats.mtl.Raise[IO, NetworkError]
      ): IO[Unit] = IO.unit
    val clientIdleDec = eraCodec.muxIncremental(TxSubmission2.State.Idle, ChainSync.Role.Server)
    typed {
      linked(
        protocols = Set(TxSubmission2.MiniProtocolId),
        client = Mux.Config(sduSize = 65535, maxMessageBytes = 3000000),
        server = Mux.Config(
          role = Mux.Role.Responder,
          sduSize = 65535,
          ingress = IngressLimits.Ingress.symmetric(_ => 3000000L)
        )
      ).use { (client, server) =>
        for
          c <- client.channel(TxSubmission2.MiniProtocolId)
          s <- server.channel(TxSubmission2.MiniProtocolId)
          res <- Resource
            .make(
              typed(
                TxSubmission2Runtime.server(
                  s,
                  sink,
                  eraCodec,
                  TxSubmission2Runtime.eraRules,
                  TxSubmission2Runtime.ServerSettings(),
                  _ => ProtocolError.UnknownTxSubmission2TagStateArity
                )
              ).start
            )(_.cancel)
            .use { serverFiber =>
              for
                clientResult <- typed {
                  for
                    _ <- c.send(hex("8106"))
                    _ <- c.recv(TxSubmission2.maxMessageBytes(TxSubmission2.State.Idle))(
                      clientIdleDec
                    )
                    _ <- c.send(hex("82019f8282065820" + id.hex + "0aff"))
                    _ <- c.recv(TxSubmission2.maxMessageBytes(TxSubmission2.State.Idle))(
                      clientIdleDec
                    )
                    _ <- c.send(replyTxsCrossWithTrailing)
                  yield ()
                }
                serverResult <- serverFiber.joinWithNever
              yield (clientResult, serverResult)
            }
        yield res
      }
    }.map { result =>
      assertEquals(
        result,
        Right((Right(()), Left(NetworkError.IngressLimit(TxSubmission2.MiniProtocolId, 2500006))))
      )
    }

  test("MuxChannel.recv drains queued SDUs before decoding past 131,070 bytes"):
    import xyz.kd5ujc.scarab.protocol.{
      ChainSync,
      ProtocolError,
      TxSubmission2,
      TxSubmission2Fixtures
    }
    val id =
      Bytes.fromHex("d36a2619a672494604e11bb447cbcf5231e9f2ba25c2169177edc941bd50ad6c").toOption.get
    val conwayEntry = Bytes.fromHex("82065820" + id.hex).toOption.get
    val badEntry = Bytes.fromHex("82085820" + id.hex).toOption.get
    val queuedPast131070 =
      Bytes.fromHex("82029f").toOption.get ++ Vector.fill(3641)(conwayEntry).reduce(_ ++ _) ++
        badEntry ++ Bytes.fromHex("ff").toOption.get
    assert(queuedPast131070.size > 2 * 65535)
    val decoder = TxSubmission2
      .eraCodec(TxSubmission2Fixtures.structural)
      .muxIncremental(TxSubmission2.State.Idle, ChainSync.Role.Server)
    typed {
      linked(
        protocols = Set(TxSubmission2.MiniProtocolId, 2),
        client = Mux.Config(sduSize = 40000),
        server = Mux.Config(role = Mux.Role.Responder, sduSize = 40000)
      ).use { (client, server) =>
        for
          c <- client.channel(TxSubmission2.MiniProtocolId)
          s <- server.channel(TxSubmission2.MiniProtocolId)
          c2 <- client.channel(2)
          s2 <- server.channel(2)
          _ <- c.send(queuedPast131070)
          _ <- c.flush
          _ <- c2.send(payload(1))
          _ <- s2.recvPrefix(1)(exactly(1))
          got <- s.recv(TxSubmission2.maxMessageBytes(TxSubmission2.State.Idle))(decoder)
        yield got
      }
    }.map(got =>
      assertEquals(
        got,
        Left(
          NetworkError.Decode(
            TxSubmission2.MiniProtocolId,
            ProtocolError.ExpectedShelleyBasedTransactionID
          )
        )
      )
    ) *> {
      import xyz.kd5ujc.scarab.protocol.TxSubmission2Engine
      val decodedIds = new java.util.concurrent.atomic.AtomicInteger(0)
      val countingCodec = TxSubmission2Engine
        .fromCodecs[Bytes, Bytes](
          maxOriginalBytes = TxSubmission2.MaxOriginalBytes,
          maxAdvertisedSize = TxSubmission2.MaxOriginalBytes.toLong + 16L,
          maxMessageBytes = TxSubmission2.maxMessageBytes,
          encodeId = id => Right(id),
          decodeId = bytes => {
            val _ = decodedIds.incrementAndGet()
            if bytes.byteOr(1)(-1)(_ & 255) == 8 then
              Left(ProtocolError.ExpectedShelleyBasedTransactionID)
            else Right(bytes)
          },
          encodeBody = b => Right(b),
          decodeBody = b => Right(b),
          checkOffer = _ => Right(()),
          advertisedSize = n => Right(n.toLong),
          bodyId = b => Right(b)
        )
        .toOption
        .get
      val countingDecoder =
        countingCodec.muxIncremental(TxSubmission2Engine.State.Idle, ChainSync.Role.Server)
      typed {
        linked(
          protocols = Set(TxSubmission2.MiniProtocolId, 2),
          client = Mux.Config(sduSize = 40000),
          server = Mux.Config(role = Mux.Role.Responder, sduSize = 40000)
        ).use { (client, server) =>
          for
            c <- client.channel(TxSubmission2.MiniProtocolId)
            s <- server.channel(TxSubmission2.MiniProtocolId)
            c2 <- client.channel(2)
            s2 <- server.channel(2)
            _ <- c.send(queuedPast131070)
            _ <- c.flush
            _ <- c2.send(payload(1))
            _ <- s2.recvPrefix(1)(exactly(1))
            got <- s.recv(TxSubmission2.maxMessageBytes(TxSubmission2.State.Idle))(countingDecoder)
          yield got
        }
      }.map { got =>
        assertEquals(
          got,
          Left(
            NetworkError.Decode(
              TxSubmission2.MiniProtocolId,
              ProtocolError.ExpectedShelleyBasedTransactionID
            )
          )
        )
        assertEquals(decodedIds.get(), 3642)
      }
    }

  test("MuxChannel.recv preserves BlockFetch MessageByteLimitExceeded when BatchDone is coalesced"):
    import xyz.kd5ujc.scarab.protocol.{
      BlockFetch,
      BlockFetchEngine,
      CardanoBlockFetch,
      ProtocolError
    }
    val rawPayload = CardanoBlockFetch.payloadCodec(CardanoBlockFetch.RawLimits(maxRawBytes = 10))
    val rawBlock = CardanoBlockFetch.RawNtNBlock.from(payload(6), maxRawBytes = 10).toOption.get
    val blockWire = BlockFetch
      .encode(
        BlockFetch.State.Streaming,
        BlockFetch.Role.Server,
        BlockFetch.Message.Block(rawBlock),
        rawPayload
      )
      .toOption
      .get
    val doneWire = BlockFetch
      .encode(
        BlockFetch.State.Streaming,
        BlockFetch.Role.Server,
        BlockFetch.Message.BatchDone,
        rawPayload
      )
      .toOption
      .get
    assertEquals(blockWire.size, 11)
    assertEquals(doneWire.size, 2)
    val bfDecoder = BlockFetchEngine.incremental(
      BlockFetchEngine.State.Streaming,
      BlockFetchEngine.Role.Server,
      CardanoBlockFetch.pointCodec,
      rawPayload,
      BlockFetchEngine.Limits(streamingMessageBytes = 10)
    )
    typed {
      linked(protocols = Set(BlockFetch.MiniProtocolId)).use { (client, server) =>
        for
          c <- client.channel(BlockFetch.MiniProtocolId)
          s <- server.channel(BlockFetch.MiniProtocolId)
          _ <- c.send(blockWire ++ doneWire)
          got <- s.recv(10)(bfDecoder)
        yield got
      }
    }.map(got =>
      assertEquals(
        got,
        Left(NetworkError.Decode(BlockFetch.MiniProtocolId, ProtocolError.MessageByteLimitExceeded))
      )
    )

  test("MuxChannel.recv preserves TransactionReader MessageByteLimitExceeded over IngressLimit"):
    import xyz.kd5ujc.scarab.protocol.{
      ChainSync,
      Era,
      ProtocolError,
      TxSubmission2,
      TxSubmission2Engine,
      TxSubmission2Fixtures
    }
    def hex(s: String): Bytes = Bytes.fromHex(s).toOption.get
    val tx = hex("84a0a0f5f6")
    val bodyMsg =
      TxSubmission2Engine.Message.ReplyTxs(Vector(TxSubmission2.EraTx(Era.Conway, tx)))
    val failingReader = new TxSubmission2.TransactionReader:
      def body(original: Bytes): Either[ProtocolError, Bytes] =
        TxSubmission2Fixtures.structural.body(original, Era.Conway)
      def read(original: Bytes): Either[ProtocolError, Bytes] =
        Left(ProtocolError.MessageByteLimitExceeded)
      override def body(original: Bytes, era: Era): Either[ProtocolError, Bytes] =
        TxSubmission2Fixtures.structural.body(original, era)
      override def read(original: Bytes, era: Era): Either[ProtocolError, Bytes] =
        Left(ProtocolError.MessageByteLimitExceeded)
    val wire = TxSubmission2
      .eraCodec(TxSubmission2Fixtures.structural)
      .encode(TxSubmission2.State.Txs, ChainSync.Role.Client, bodyMsg)
      .toOption
      .get
    val maxBytes = 100
    val trailing = Bytes(Vector.fill(maxBytes)(0.toByte))
    assert(wire.size <= maxBytes && (wire ++ trailing).size > maxBytes)
    val muxDecoder = TxSubmission2
      .eraCodec(failingReader)
      .muxIncremental(TxSubmission2.State.Txs, ChainSync.Role.Client)
    typed {
      linked(protocols = Set(TxSubmission2.MiniProtocolId)).use { (client, server) =>
        for
          c <- client.channel(TxSubmission2.MiniProtocolId)
          s <- server.channel(TxSubmission2.MiniProtocolId)
          _ <- c.send(wire ++ trailing)
          got <- s.recv(maxBytes)(muxDecoder)
        yield got
      }
    }.map(got =>
      assertEquals(
        got,
        Left(
          NetworkError.Decode(TxSubmission2.MiniProtocolId, ProtocolError.MessageByteLimitExceeded)
        )
      )
    )

  test("MuxChannel.recv preserves fromCodecs callback MessageByteLimitExceeded over IngressLimit"):
    import xyz.kd5ujc.scarab.protocol.{ChainSync, ProtocolError, TxSubmission2, TxSubmission2Engine}
    def hex(s: String): Bytes = Bytes.fromHex(s).toOption.get
    val maxBytes = 100
    val trailing = Bytes(Vector.fill(maxBytes)(0.toByte))
    def mkCodec(
        onId: Bytes => Either[ProtocolError, Bytes] = Right(_),
        onOffer: TxSubmission2Engine.Offer[Bytes] => Either[ProtocolError, Unit] = _ => Right(()),
        onBody: Bytes => Either[ProtocolError, Bytes] = Right(_)
    ) = TxSubmission2Engine
      .fromCodecs[Bytes, Bytes](
        maxOriginalBytes = 65536,
        maxAdvertisedSize = 65552L,
        maxMessageBytes = _ => maxBytes,
        encodeId = id => Right(id),
        decodeId = onId,
        encodeBody = b => Right(b),
        decodeBody = onBody,
        checkOffer = onOffer,
        advertisedSize = n => Right(n.toLong),
        bodyId = b => Right(b)
      )
      .toOption
      .get
    val cases = Vector(
      (
        "decodeBody",
        TxSubmission2Engine.State.Txs,
        ChainSync.Role.Client,
        hex("82039f84a0a0f5f6ff"),
        mkCodec(onBody = _ => Left(ProtocolError.MessageByteLimitExceeded))
      ),
      (
        "decodeId",
        TxSubmission2Engine.State.Idle,
        ChainSync.Role.Server,
        hex("82029f450102030405ff"),
        mkCodec(onId = _ => Left(ProtocolError.MessageByteLimitExceeded))
      ),
      (
        "checkOffer",
        TxSubmission2Engine.State.Ids(false),
        ChainSync.Role.Client,
        hex("82019f824501020304050aff"),
        mkCodec(onOffer = _ => Left(ProtocolError.MessageByteLimitExceeded))
      )
    )
    cases.traverse_ { case (label, state, sender, wire, codec) =>
      assert(wire.size <= maxBytes && (wire ++ trailing).size > maxBytes, label)
      val muxDecoder = codec.muxIncremental(state, sender)
      typed {
        linked(protocols = Set(TxSubmission2.MiniProtocolId)).use { (client, server) =>
          for
            c <- client.channel(TxSubmission2.MiniProtocolId)
            s <- server.channel(TxSubmission2.MiniProtocolId)
            _ <- c.send(wire ++ trailing)
            got <- s.recv(maxBytes)(muxDecoder)
          yield got
        }
      }.map(got =>
        assertEquals(
          got,
          Left(
            NetworkError
              .Decode(TxSubmission2.MiniProtocolId, ProtocolError.MessageByteLimitExceeded)
          ),
          label
        )
      )
    }

  test("MuxChannel.recv fails immediately with IngressLimit when ReceiveBuffer is full"):
    val first = Bytes.fromHex("01020304").toOption.get
    val next = Bytes.fromHex("05").toOption.get
    typed {
      linked(
        protocols = Set(2),
        client = Mux.Config(sduSize = 4),
        server = Mux.Config(role = Mux.Role.Responder, sduSize = 4, receiveBufferLimit = 4)
      ).use { (client, server) =>
        for
          c <- client.channel(2)
          s <- server.channel(2)
          _ <- c.send(first)
          _ <- c.flush
          _ <- c.send(next)
          _ <- c.flush
          got <- s.recvPrefix(65536)(exactly(5))
        yield got
      }
    }
      .timeout(5.seconds)
      .map(got => assertEquals(got, Left(NetworkError.IngressLimit(2, 5L))))

  test(
    "MuxChannel.recv reports exact bytes for fromCodecs RequestIds, RequestTxs and ReplyIds"
  ):
    import xyz.kd5ujc.scarab.protocol.{ChainSync, TxSubmission2, TxSubmission2Engine}
    def hex(s: String): Bytes = Bytes.fromHex(s).toOption.get
    val smallLimit = 5
    val codec = TxSubmission2Engine
      .fromCodecs[Bytes, Bytes](
        maxOriginalBytes = 65536,
        maxAdvertisedSize = 65552L,
        maxMessageBytes = _ => smallLimit,
        encodeId = id => Right(id),
        decodeId = id => Right(id),
        encodeBody = b => Right(b),
        decodeBody = b => Right(b),
        checkOffer = _ => Right(()),
        advertisedSize = n => Right(n.toLong),
        bodyId = b => Right(b)
      )
      .toOption
      .get
    val cases = Vector(
      (
        TxSubmission2Engine.State.Init,
        ChainSync.Role.Client,
        hex("811a00000006"),
        6L
      ),
      (
        TxSubmission2Engine.State.Idle,
        ChainSync.Role.Server,
        hex("8400f5001818"),
        6L
      ),
      (
        TxSubmission2Engine.State.Idle,
        ChainSync.Role.Server,
        hex("82029f42abcdff"),
        7L
      ),
      (
        TxSubmission2Engine.State.Ids(false),
        ChainSync.Role.Client,
        hex("82019f820001ff"),
        7L
      )
    )
    cases.traverse_ { (state, role, overWire, expectedBytes) =>
      assertEquals(overWire.size.toLong, expectedBytes)
      val muxDecoder = codec.muxIncremental(state, role)
      Vector(overWire, overWire ++ hex("00")).traverse_ { payloadBytes =>
        typed {
          linked(protocols = Set(TxSubmission2.MiniProtocolId)).use { (client, server) =>
            for
              c <- client.channel(TxSubmission2.MiniProtocolId)
              s <- server.channel(TxSubmission2.MiniProtocolId)
              _ <- c.send(payloadBytes)
              got <- s.recv(smallLimit)(muxDecoder)
            yield got
          }
        }.map(got =>
          assertEquals(
            got,
            Left(NetworkError.IngressLimit(TxSubmission2.MiniProtocolId, expectedBytes))
          )
        )
      }
    }

  test(
    "Mux.awaitResponderInput restores unread suffix unconditionally and checks limit on offer"
  ):
    def hex(s: String): Bytes = Bytes.fromHex(s).toOption.get
    val drainRestoredPastLimit = typed {
      linked(
        protocols = Set(1, 2),
        client = Mux.Config(sduSize = 10),
        server = Mux.Config(
          role = Mux.Role.Responder,
          sduSize = 10,
          ingress = IngressLimits.Ingress.symmetric(_ => 5L)
        )
      ).use { (client, server) =>
        for
          c1 <- client.channel(1)
          c2 <- client.channel(2)
          s1 <- server.channel(1)
          s2 <- server.channel(2)
          _ <- c1.send(hex("010203"))
          m1 <- s1.recvPrefix(10)(exactly(1))
          _ <- c1.send(hex("04050607"))
          _ <- c2.send(hex("aa"))
          _ <- s2.recvPrefix(10)(exactly(1))
          _ <- server.awaitResponderInput(1)
          m2 <- s1.recvPrefix(10)(exactly(6))
        yield (m1, m2)
      }
    }.map(res => assertEquals(res, Right((hex("01"), hex("020304050607")))))

    val nextOfferCrossesLimit = typed {
      linked(
        protocols = Set(1, 2),
        client = Mux.Config(sduSize = 2),
        server = Mux.Config(
          role = Mux.Role.Responder,
          sduSize = 2,
          ingress = IngressLimits.Ingress.symmetric(_ => 5L)
        )
      ).use { (client, server) =>
        for
          c1 <- client.channel(1)
          c2 <- client.channel(2)
          s1 <- server.channel(1)
          s2 <- server.channel(2)
          _ <- c1.send(hex("010203"))
          _ <- c2.send(hex("aa"))
          _ <- s2.recvPrefix(10)(exactly(1))
          m1 <- s1.recvPrefix(10)(exactly(1))
          _ <- c1.send(hex("0405"))
          _ <- c2.send(hex("bb"))
          _ <- s2.recvPrefix(10)(exactly(1))
          _ <- server.awaitResponderInput(1)
          _ <- c1.send(hex("0607"))
          ended <- server.closed
        yield (m1, ended)
      }
    }.map(res => assertEquals(res, Right((hex("01"), NetworkError.IngressLimit(1, 6L)))))

    drainRestoredPastLimit *> nextOfferCrossesLimit

  test("a receive that captures the queued batch takes its ingress charge with it"):
    // `recv` empties the ingress queue and resets its byte count in one step
    // (`Network/Mux.hs:712-723`, `Network/Mux/Ingress.hs:120-132`, ouroboros-network c45735a5):
    // the second message, captured but not yet read, no longer counts against the next SDU
    def hex(s: String): Bytes = Bytes.fromHex(s).toOption.get
    typed {
      linked(
        protocols = Set(1, 2),
        client = Mux.Config(sduSize = 2),
        server = Mux.Config(
          role = Mux.Role.Responder,
          sduSize = 2,
          ingress = IngressLimits.Ingress.symmetric(_ => 4L)
        )
      ).use { (client, server) =>
        for
          c1 <- client.channel(1)
          c2 <- client.channel(2)
          s1 <- server.channel(1)
          s2 <- server.channel(2)
          _ <- c1.send(hex("0102"))
          _ <- c1.send(hex("0304"))
          _ <- c1.flush
          _ <- c2.send(hex("aa"))
          _ <- s2.recvPrefix(10)(exactly(1))
          m1 <- s1.recvPrefix(10)(exactly(2))
          _ <- c1.send(hex("050607"))
          _ <- c1.flush
          _ <- c2.send(hex("bb"))
          _ <- s2.recvPrefix(10)(exactly(1))
          m2 <- s1.recvPrefix(10)(exactly(2))
          m3 <- s1.recvPrefix(10)(exactly(3))
          failure <- server.failure
        yield (m1, m2, m3, failure)
      }
    }.map(res => assertEquals(res, Right((hex("0102"), hex("0304"), hex("050607"), None))))

  test("each queued SDU charges its 8-byte header under framed accounting, and none under payload"):
    // network-mux 1.2.0.0 adds `msHeaderLength` to the count of every SDU it queues
    // (`Network/Mux/Ingress.hs:147`, ouroboros-network f4bf3dd0): one message cut into SDUs of 4
    // and 1 bytes charges 12 + 9 = 21 bytes there, past a limit of 20, and 5 bytes under 0.11.0.0.
    // The limit is the responder's: the initiator's would refuse the first SDU.
    def hex(s: String): Bytes = Bytes.fromHex(s).toOption.get
    def bySide(accounting: IngressLimits.Accounting) = IngressLimits.Ingress(
      (_, role) =>
        role match
          case Mux.Role.Responder => 20L
          case Mux.Role.Initiator => 1L
      ,
      accounting,
      IngressLimits.IdleInitiator.Queued
    )
    def run(accounting: IngressLimits.Accounting) = typed {
      linked(
        protocols = Set(1, 2),
        client = Mux.Config(sduSize = 4),
        server = Mux.Config(role = Mux.Role.Responder, ingress = bySide(accounting))
      ).use { (client, server) =>
        for
          c1 <- client.channel(1)
          c2 <- client.channel(2)
          s2 <- server.channel(2)
          _ <- c1.send(hex("0102030405"))
          failure <- accounting match
            case IngressLimits.Accounting.Framed => server.closed.map(Some(_))
            // the second protocol's byte, sent after both SDUs, shows they have been read
            case IngressLimits.Accounting.Payload =>
              c1.flush *> c2.send(hex("aa")) *> s2.recvPrefix(10)(exactly(1)) *> server.failure
        yield failure
      }
    }
    run(IngressLimits.Accounting.Framed).map(r =>
      assertEquals(r, Right(Some(NetworkError.IngressLimit(1, 21L))))
    ) *> run(IngressLimits.Accounting.Payload).map(r => assertEquals(r, Right(None)))

  /** A mux of the Leios build's limits over a raw bearer, its side of `protocol` being `role`, with
    * `body` given what writes an SDU of the peer's for a mini-protocol. The connection's own role
    * is `owner`: the mux is duplex when the two differ, as a connection is that the peer dialled
    * and our clients run on, or that we dialled and our servers run on.
    */
  private def leiosMux[A](protocol: Int, role: Mux.Role, owner: Mux.Role)(
      body: (Mux[IO], (Int, Bytes) => IO[Unit]) => Handle[IO, NetworkError] ?=> IO[A]
  ): IO[Either[NetworkError, A]] =
    typed {
      Bearer.inMemory[IO]().flatMap { (ours, raw) =>
        val config = Mux.Config(
          role = owner,
          duplex = owner != role,
          ingress = IngressLimits.nodeToNode(ReferenceBuild.Leios)
        )
        val sender = role match
          case Mux.Role.Initiator => WireMux.Direction.Responder
          case Mux.Role.Responder => WireMux.Direction.Initiator
        Mux.resource(ours, Set(protocol, marker), config).use { mux =>
          body(
            mux,
            (id, input) =>
              WireMux
                .encode(WireMux.Sdu(0, id, sender, input))
                .fold(error => fail(error.message), b => raw.write(Chunk.array(b.toArray)))
          )
        }
      }
    }

  /** The mini-protocol whose byte, read after another's SDUs, shows that those have been read. */
  private val marker = 99

  // every limit of a node-to-node mini-protocol under the Leios build but the two of tens of
  // megabytes (BlockFetch's and LeiosFetch's replies), whose numbers `IngressLimitsSuite` has
  Vector(
    (Protocols.ChainSync, Mux.Role.Initiator, 464640L),
    (Protocols.ChainSync, Mux.Role.Responder, 72141L),
    (Protocols.BlockFetch, Mux.Role.Responder, 78586L),
    (Protocols.TxSubmission2, Mux.Role.Initiator, 101926L),
    (Protocols.TxSubmission2, Mux.Role.Responder, 722084L),
    (Protocols.KeepAlive, Mux.Role.Initiator, 1416L),
    (Protocols.KeepAlive, Mux.Role.Responder, 1416L),
    (Protocols.PeerSharing, Mux.Role.Initiator, 5760L),
    (Protocols.PeerSharing, Mux.Role.Responder, 1584L),
    (Protocols.LeiosNotify, Mux.Role.Initiator, 1689600L),
    (Protocols.LeiosNotify, Mux.Role.Responder, 1689600L),
    (Protocols.LeiosFetch, Mux.Role.Responder, 1000000L)
  ).flatMap((protocol, role, limit) =>
    Mux.Role.values.toVector.map(owner => (protocol, role, owner, limit))
  ).foreach { (protocol, role, owner, limit) =>
    test(
      s"Leios: protocol $protocol queues $limit framed bytes for the $role, and not one more, " +
        s"where the connection's own role is $owner"
    ):
      // SDUs of at most 12,288 bytes whose payloads and 8-byte headers come to the limit exactly;
      // the last two share what is left, so that neither is empty
      val sdu = IngressLimits.SduPayloadBytes + WireMux.HeaderBytes
      val whole = (limit / sdu - 1).max(0L).toInt
      val rest = limit - whole * sdu
      val before = Vector.fill(whole)(IngressLimits.SduPayloadBytes) :+
        (rest / 2 - WireMux.HeaderBytes)
      val last = rest - rest / 2 - WireMux.HeaderBytes
      val within = leiosMux(protocol, role, owner)((mux, write) =>
        for
          _ <- mux.channel(protocol, role)
          marked <- mux.channel(marker, role)
          _ <- (before :+ last).traverse_(size => write(protocol, payload(size.toInt)))
          _ <- write(marker, payload(1))
          _ <- marked.recvPrefix(1)(exactly(1))
          failure <- mux.failure
        yield failure
      )
      val past = leiosMux(protocol, role, owner)((mux, write) =>
        for
          _ <- mux.channel(protocol, role)
          _ <- (before :+ (last + 1)).traverse_(size => write(protocol, payload(size.toInt)))
          ended <- mux.closed
        yield ended
      )
      for
        within <- within
        past <- past
      yield
        assertEquals(within, Right(None))
        assertEquals(past, Right(NetworkError.IngressLimit(protocol, limit + 1)))
  }

  test("Leios: a LeiosFetch client on a connection the peer dialled queues more than a server may"):
    // the replies it asked for: its own limit is 66,000,000 bytes, a server's 1,000,000
    val replies = Vector.fill(90)(IngressLimits.SduPayloadBytes)
    leiosMux(Protocols.LeiosFetch, Mux.Role.Initiator, Mux.Role.Responder)((mux, write) =>
      for
        client <- mux.channel(Protocols.LeiosFetch, Mux.Role.Initiator)
        marked <- mux.channel(marker, Mux.Role.Initiator)
        _ <- replies.traverse_(size => write(Protocols.LeiosFetch, payload(size.toInt)))
        _ <- write(marker, payload(1))
        _ <- marked.recvPrefix(1)(exactly(1))
        first <- client.recvPrefix(3)(exactly(3))
        ended <- mux.failure
      yield (first.size, ended)
    ).map(r => assertEquals(r, Right((3, None))))

  Vector(Protocols.LeiosNotify, Protocols.LeiosFetch).foreach { protocol =>
    test(s"Leios: a reply on protocol $protocol ends the connection unless its client is running"):
      val unexpected = Right(NetworkError.UnexpectedIngress(protocol))
      for
        before <- leiosMux(protocol, Mux.Role.Initiator, Mux.Role.Initiator)((mux, write) =>
          write(protocol, payload(3)) *> mux.closed
        )
        after <- leiosMux(protocol, Mux.Role.Initiator, Mux.Role.Initiator)((mux, write) =>
          for
            client <- mux.channel(protocol)
            _ <- write(protocol, payload(3))
            _ <- client.recvPrefix(3)(exactly(3))
            _ <- client.drain(IO.unit)
            running <- mux.failure
            _ = assertEquals(running, None)
            _ <- write(protocol, payload(3))
            ended <- mux.closed
          yield ended
        )
      yield
        assertEquals(before, unexpected)
        assertEquals(after, unexpected)

    test(s"Leios: a request on protocol $protocol waits for its server, which starts on demand"):
      leiosMux(protocol, Mux.Role.Responder, Mux.Role.Responder)((mux, write) =>
        for
          _ <- write(protocol, payload(3))
          _ <- write(marker, payload(1))
          marked <- mux.channel(marker)
          _ <- marked.recvPrefix(1)(exactly(1))
          server <- mux.channel(protocol)
          got <- server.recvPrefix(3)(exactly(3))
          ended <- mux.failure
        yield (got, ended)
      ).map(r => assertEquals(r, Right((payload(3), None))))
  }

  test("a restarted responder receives the restored suffix and newly queued frames as one batch"):
    def hex(s: String): Bytes = Bytes.fromHex(s).toOption.get
    Vector(2, 4).traverse_ { sdu =>
      typed {
        linked(
          protocols = Set(1, 2),
          client = Mux.Config(sduSize = sdu),
          server = Mux.Config(
            role = Mux.Role.Responder,
            ingress = IngressLimits.Ingress.symmetric(_ => 4L)
          )
        ).use { (client, server) =>
          for
            c1 <- client.channel(1)
            c2 <- client.channel(2)
            s1 <- server.channel(1)
            s2 <- server.channel(2)
            sendAndObserve = (bytes: Bytes) =>
              c1.send(bytes) *> c1.flush *> c2.send(hex("aa")) *>
                s2.recvPrefix(10)(exactly(1))
            _ <- sendAndObserve(hex("01020304"))
            first <- s1.recvPrefix(10)(exactly(2))
            _ <- server.finishResponder(1)
            _ <- sendAndObserve(hex("0506"))
            second <- s1.recvPrefix(10)(exactly(2))
            _ <- sendAndObserve(hex("070809"))
            third <- s1.recvPrefix(10)(exactly(2))
            fourth <- s1.recvPrefix(10)(exactly(3))
          yield Vector(first, second, third, fourth)
        }
      }.map(r =>
        assertEquals(r, Right(Vector("0102", "0304", "0506", "070809").map(hex)), s"sdu=$sdu")
      )
    }

  test("NodeToNodeServer with responders = None accounts unread suffix before restart arrival"):
    import xyz.kd5ujc.scarab.protocol.{
      ChainSync,
      ChainSyncFixtures,
      TxSubmission2,
      TxSubmission2Fixtures
    }
    def hex(s: String): Bytes = Bytes.fromHex(s).toOption.get
    typed {
      (
        Ref[IO].of(0),
        Deferred[IO, Unit],
        Deferred[IO, Unit]
      ).tupled.toResource
        .flatMap { (episodes, episode2Ready, episode2Hold) =>
          val idleSource = new ChainSyncServer.Source[IO, Bytes]:
            def intersect(points: Vector[ChainSync.Point]) =
              IO.pure(Right(ChainSync.Point.Origin -> ChainSync.Tip.Origin))
            def poll = IO.pure(None)
            def await = IO.never
          val handlers = ServerHandlers[IO, Bytes](
            ChainSyncFixtures.rawItem,
            Resource.eval(
              episodes
                .updateAndGet(_ + 1)
                .flatMap(n => (episode2Ready.complete(()) *> episode2Hold.get).whenA(n == 2))
                .as(idleSource)
            ),
            Peers.blocksOf((_, _) => IO.pure(Peers.answer(None))),
            new TxSubmissionServer.Sink[IO]:
              def reader = TxSubmission2Fixtures.structural
              def known(id: Bytes) = IO.pure(false)
              def submit(originals: Vector[TxSubmission2.EraTx])(using
                  cats.mtl.Raise[IO, NetworkError]
              ) = IO.pure(0)
          )
          val installed = NodeToNodeServer.applicationProtocols(false)
          val limitCfg = Mux.Config(
            role = Mux.Role.Responder,
            ingress =
              IngressLimits.Ingress.symmetric(p => if p == Protocols.ChainSync then 5L else 65536L)
          )
          for
            pair <- linked(protocols = NodeToNodeServer.Protocol, server = limitCfg)
            (client, server) = pair
            _ <- Resource.eval(client.installApplication(installed, Set.empty))
            _ <- NodeToNodeServer.start(server, handlers, responders = None)
          yield (client, server, episode2Ready)
        }
        .use { (client, server, episode2Ready) =>
          for
            c <- client.channel(Protocols.ChainSync, Mux.Role.Initiator)
            _ <- c.send(hex("81070102"))
            _ <- episode2Ready.get
            _ <- c.send(hex("03040506"))
            ended <- server.closed
          yield ended
        }
    }.map(res => assertEquals(res, Right(NetworkError.IngressLimit(Protocols.ChainSync, 6L))))
