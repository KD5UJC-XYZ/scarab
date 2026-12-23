// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.data.NonEmptyVector
import cats.effect.{Deferred, IO, Ref}
import cats.effect.std.Queue
import cats.mtl.Raise
import cats.mtl.syntax.all.*
import cats.syntax.all.*
import java.nio.charset.StandardCharsets.US_ASCII
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.leios.{BytesSize, EbBounds, LeiosFetchRequest}
import xyz.kd5ujc.scarab.network.{
  FailsOnUncaught,
  Fibers,
  LeiosFetchJob,
  LeiosFetchJobActions,
  LeiosFetchPipelined,
  LeiosFetchServer,
  MuxChannel,
  NetworkError,
  Peers,
  Protocols,
  Settled
}
import xyz.kd5ujc.scarab.protocol.{EbHash, EbPoint, LeiosFetch, LeiosFetchFault}
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64
import xyz.kd5ujc.scarab.storage.LeiosStoreSuite.slot

import Peers.*

/** The pipelined LeiosFetch client over the peer's requests to send, against a scripted server that
  * answers when the test says so, in simulated time: the cases of
  * `Test/Consensus/Leios/LeiosFetch/Client.hs` of ouroboros-consensus ee9649b0, which tell the
  * server's delays from the client's by the time; and cases of Scarab's own for how the client ends
  * while it waits for work, for the operations attached to a request, and for a reply that comes
  * before its request's send has returned. A request is told by the slot of its point.
  */
class LeiosFetchPipelinedSuite extends FailsOnUncaught:
  private def request(n: Int): LeiosFetchRequest.Block =
    val one = BytesSize.wrap(1)
    LeiosFetchRequest.Block(
      EbPoint(slot(n.toLong), EbHash.fromBytes(Bytes(Vector.fill(32)(1)))),
      one,
      EbBounds(one, one, Word64.fromUnsigned(1L))
    )

  /** What the test sees and moves of a run. `received` are the messages that reached the server,
    * `None` for `MsgDone`; `outstanding` how many of them the server had yet to answer, now and at
    * most; `handled` the replies handed to their requests. `answer` lets the server answer its
    * oldest request not answered yet.
    */
  private final case class Run(
      requests: LeiosRequestsToSend[IO],
      received: Ref[IO, Vector[Option[Int]]],
      outstanding: Ref[IO, (Int, Int)],
      handled: Ref[IO, Vector[Int]],
      answer: IO[Unit],
      ended: Deferred[IO, Either[NetworkError, Unit]],
      settle: IO[Unit]
  ):
    def offer(n: Int, more: Int*): IO[Unit] =
      requests.offer(NonEmptyVector.of(n, more*).map(request))

    /** What has reached the server, what was handled and how the client ended, once every fiber has
      * done all it can.
      */
    def observed: IO[(Vector[Option[Int]], Vector[Int], Option[Either[NetworkError, Unit]])] =
      settle *> (received.get, handled.get, ended.tryGet).tupled

  /** `test` beside the client, run over the requests `test` offers from the state `before` leaves.
    * `onReply` is called with each reply handed on, and what it gives is run once the reply is
    * recorded.
    */
  private def running[A](
      settle: IO[Unit],
      settings: LeiosFetchPipelined.Settings = LeiosFetchPipelined.Settings(),
      before: LeiosRequestsToSend[IO] => IO[Unit] = _ => IO.unit,
      onReply: Int => Net ?=> IO[Unit] = _ => IO.unit,
      actions: Int => LeiosFetchJobActions[IO] = _ => LeiosFetchJobActions.none,
      channel: MuxChannel[IO] => MuxChannel[IO] = identity
  )(test: Run => IO[A]): IO[A] =
    typed(
      linked(protocols = Set(Protocols.LeiosFetch)).use { (c, s) =>
        for
          cc <- c.channel(Protocols.LeiosFetch)
          sc <- s.channel(Protocols.LeiosFetch)
          requests <- LeiosRequestsToSend.create[IO]
          _ <- before(requests)
          received <- Ref.of[IO, Vector[Option[Int]]](Vector.empty)
          outstanding <- Ref.of[IO, (Int, Int)]((0, 0))
          handled <- Ref.of[IO, Vector[Int]](Vector.empty)
          answers <- Queue.unbounded[IO, Unit]
          ended <- Deferred[IO, Either[NetworkError, Unit]]
          client = typed(
            LeiosFetchPipelined.run[IO, Unit](
              channel(cc),
              LeiosFetchJobs
                .next(
                  requests,
                  LeiosFetchJobs.of[IO](
                    _,
                    (asked, _) =>
                      val n = asked.point.slot.toBigInt.toInt
                      val handling = onReply(n)
                      handled.update(_ :+ n) *> handling
                    ,
                    (_, _) => IO.unit
                  )
                )
                .map(_.map {
                  case LeiosFetchJob.Block(point, _, onReply) =>
                    LeiosFetchJob.Block(point, actions(point.slot.toBigInt.toInt), onReply)
                  case other => other
                }),
              settings
            )
          ).flatMap(ended.complete).void
          run = Run(requests, received, outstanding, handled, answers.offer(()), ended, settle)
          result <- (
            server(sc, received, outstanding, answers).background,
            client.background
          ).tupled
            .surround(test(run))
        yield result
      }
    ).flatMap(_.fold(e => IO.raiseError(new AssertionError(e.toString)), IO.pure))

  /** Reads every request as it arrives and answers them in order, each when `answers` lets it, so
    * that a request sent while an answer is outstanding is seen before that answer.
    */
  private def server(
      channel: MuxChannel[IO],
      received: Ref[IO, Vector[Option[Int]]],
      outstanding: Ref[IO, (Int, Int)],
      answers: Queue[IO, Unit]
  ): IO[Either[NetworkError, Unit]] =
    Fibers.scoped[IO, NetworkError, Unit](NetworkError.Defect(_)) {
      Queue.unbounded[IO, Unit].flatMap { asked =>
        def read: IO[Unit] =
          channel
            .recv(LeiosFetchServer.IdleByteLimit)(LeiosFetch.incremental(LeiosFetch.State.Idle))
            .flatMap {
              case LeiosFetch.Message.BlockRequest(point) =>
                received.update(_ :+ Some(point.slot.toBigInt.toInt)) *>
                  outstanding.update((now, most) => (now + 1, most.max(now + 1))) *>
                  asked.offer(()) *> read
              case LeiosFetch.Message.Done => received.update(_ :+ None)
              case other => IO.raiseError(new AssertionError(s"not scripted: $other"))
            }
        val body = LeiosFetch
          .encode(LeiosFetch.Message.Block(Bytes(Vector(0xa0.toByte))))
          .fold(e => fail(e.toString), identity)
        val reply =
          (asked.take *> answers.take *> outstanding.update((now, most) => (now - 1, most)) *>
            channel.send(body)).foreverM.void
        read.race(reply).void
      }
    }

  private def sent(ns: Int*): Vector[Option[Int]] = ns.toVector.map(Some(_))

  test("the client sends a request as soon as it has one, even while a reply is outstanding") {
    Settled(settle =>
      running(settle) { run =>
        for
          _ <- run.offer(1)
          first <- run.observed
          _ <- run.offer(2)
          second <- run.observed
          _ <- run.answer *> run.answer
          answered <- run.observed
        yield
          assertEquals(first, (sent(1), Vector.empty[Int], None))
          assertEquals(second, (sent(1, 2), Vector.empty[Int], None))
          assertEquals(answered, (sent(1, 2), Vector(1, 2), None))
      }
    )
  }

  test("the client keeps at most its depth of requests outstanding") {
    Settled(settle =>
      running(settle, LeiosFetchPipelined.Settings(depth = 2)) { run =>
        for
          _ <- run.offer(1, 2, 3)
          full <- run.observed
          _ <- run.answer
          freed <- run.observed
          // replies collected while the client waits for work leave their places free
          _ <- run.answer *> run.answer *> settle *> run.offer(4, 5, 6)
          again <- run.observed
        yield
          assertEquals(full, (sent(1, 2), Vector.empty[Int], None))
          assertEquals(freed, (sent(1, 2, 3), Vector(1), None))
          assertEquals(again, (sent(1, 2, 3, 4, 5), Vector(1, 2, 3), None))
      }
    )
  }

  test("the client's own depth is the most requests it leaves outstanding") {
    val depth = LeiosFetchPipelined.PipelineDepth
    Settled(settle =>
      running(settle) { run =>
        for
          _ <- run.offer(1, (2 to depth + 1)*)
          full <- run.observed
          _ <- run.answer
          freed <- run.observed
        yield
          assertEquals(full._1, sent((1 to depth)*))
          assertEquals(freed._1, sent((1 to depth + 1)*))
      }
    )
  }

  test(
    "the client, once told to stop, ignores the replies still outstanding, then sends MsgDone"
  ) {
    Settled(settle =>
      running(settle) { run =>
        for
          _ <- run.offer(1, 2)
          _ <- settle *> run.requests.terminate
          stopped <- run.observed
          _ <- run.answer
          draining <- run.observed
          _ <- run.answer
          drained <- run.observed
        yield
          // nothing more is sent until both replies are in, and neither is handed on
          assertEquals(stopped, (sent(1, 2), Vector.empty[Int], None))
          assertEquals(draining, (sent(1, 2), Vector.empty[Int], None))
          assertEquals(drained, (sent(1, 2) :+ None, Vector.empty[Int], Some(Right(()))))
      }
    )
  }

  /** The operations of a request that note each as it is run: the request sent only if `wanted`. */
  private def noted(seen: Ref[IO, Vector[Hook]], wanted: Int => IO[Boolean])(
      n: Int
  ): LeiosFetchJobActions[IO] = new LeiosFetchJobActions[IO]:
    def beforeDispatch(using Raise[IO, NetworkError]): IO[Boolean] =
      seen.update(_ :+ Hook.Dispatch(n)) *> wanted(n)
    def beforeReceive(using Raise[IO, NetworkError]): IO[Unit] = seen.update(_ :+ Hook.Receive(n))
    def withReplyHandler(handling: IO[Unit])(using Raise[IO, NetworkError]): IO[Unit] =
      handling.guarantee(seen.update(_ :+ Hook.Cleaned(n)))

  private enum Hook:
    case Dispatch(n: Int)
    case Receive(n: Int)
    case Cleaned(n: Int)

  // `cleaned` of the reference's case: the handler's clean-up runs also for an ignored reply
  test("the clean-up of a reply's handler runs for each reply ignored after the stop") {
    Settled(settle =>
      Ref.of[IO, Vector[Hook]](Vector.empty).flatMap { seen =>
        running(settle, actions = noted(seen, _ => true.pure[IO])) { run =>
          for
            _ <- run.offer(1, 2)
            _ <- settle *> run.requests.terminate *> run.answer *> run.answer
            ended <- run.observed
            hooks <- seen.get
          yield
            assertEquals(ended, (sent(1, 2) :+ None, Vector.empty[Int], Some(Right(()))))
            // the receiver's, in its order; the dispatches are the sender's, beside them
            assertEquals(
              hooks.filter { case Hook.Dispatch(_) => false; case _ => true },
              Vector(Hook.Receive(1), Hook.Cleaned(1), Hook.Receive(2), Hook.Cleaned(2))
            )
        }
      }
    )
  }

  test("the clean-up of a reply's handler runs when the reply is refused") {
    val fault = NetworkError.LeiosFetchInvalidReply(
      LeiosFetchFault.TxsCountMismatch(request(1).point, received = 0, requested = 1)
    )
    Settled(settle =>
      Ref.of[IO, Vector[Hook]](Vector.empty).flatMap { seen =>
        running(
          settle,
          onReply = _ => fault.raise[IO, Unit],
          actions = noted(seen, _ => true.pure[IO])
        ) { run =>
          for
            _ <- run.offer(1) *> run.answer
            ended <- run.observed
            hooks <- seen.get
          yield
            assertEquals(ended._3, Some(Left(fault)))
            assertEquals(hooks, Vector(Hook.Dispatch(1), Hook.Receive(1), Hook.Cleaned(1)))
        }
      }
    )
  }

  test("a request is asked whether it is still wanted only once it has a place, and then skipped") {
    Settled(settle =>
      (Ref.of[IO, Vector[Hook]](Vector.empty), Ref.of[IO, Boolean](true)).flatMapN {
        (seen, wanted) =>
          running(
            settle,
            LeiosFetchPipelined.Settings(depth = 1),
            actions = noted(seen, n => if n == 2 then wanted.get else true.pure[IO])
          ) { run =>
            for
              _ <- run.offer(1, 2, 3)
              full <- run.observed
              waiting <- seen.get
              _ <- wanted.set(false) *> run.answer
              freed <- run.observed
              hooks <- seen.get
            yield
              assertEquals(full._1, sent(1))
              assertEquals(waiting, Vector(Hook.Dispatch(1), Hook.Receive(1)))
              // the third takes the place the second did not
              assertEquals(freed, (sent(1, 3), Vector(1), None))
              assertEquals(
                hooks.collect { case Hook.Dispatch(n) => n },
                Vector(1, 2, 3)
              )
          }
      }
    )
  }

  /** The client's channel, whose first send reaches the peer and then does not return before `held`
    * is given.
    */
  private def slowToReturn(held: Deferred[IO, Unit])(channel: MuxChannel[IO]): MuxChannel[IO] =
    new ForwardingChannel(channel):
      override def send(message: Bytes)(using Raise[IO, NetworkError]): IO[Unit] =
        super.send(message) *> held.get

  /** The client's channel, whose sends reach no peer and are refused once `held` is given. */
  private def refusing(held: Deferred[IO, Unit], error: NetworkError)(
      channel: MuxChannel[IO]
  ): MuxChannel[IO] =
    new ForwardingChannel(channel):
      override def send(message: Bytes)(using Raise[IO, NetworkError]): IO[Unit] =
        held.get *> error.raise[IO, Unit]

  test("a reply is handled before the send of its request has returned") {
    Settled(settle =>
      Deferred[IO, Unit].flatMap { held =>
        running(settle, channel = slowToReturn(held)) { run =>
          for
            _ <- run.offer(1) *> run.answer
            early <- run.observed
            _ <- held.complete(()) *> settle *> run.requests.terminate
            ended <- run.observed
          yield
            assertEquals(early, (sent(1), Vector(1), None))
            assertEquals(ended, (sent(1) :+ None, Vector(1), Some(Right(()))))
        }
      }
    )
  }

  test("a send that is refused ends the client with its error, though the reply is awaited") {
    val refused: NetworkError = NetworkError.Timeout(Protocols.LeiosFetch, "send")
    Settled(settle =>
      Deferred[IO, Unit].flatMap { held =>
        running(settle, channel = refusing(held, refused)) { run =>
          for
            _ <- run.offer(1)
            waiting <- run.observed
            _ <- held.complete(())
            ended <- run.observed
          yield
            assertEquals(waiting, (Vector.empty, Vector.empty, None))
            assertEquals(ended, (Vector.empty, Vector.empty, Some(Left(refused))))
        }
      }
    )
  }

  test("a reply's time limit runs from its request's dispatch, not from the send's return") {
    Settled.timed(_ =>
      Deferred[IO, Unit].flatMap { held =>
        running(IO.unit, channel = slowToReturn(held)) { run =>
          for
            start <- IO.monotonic
            _ <- run.offer(1)
            result <- run.ended.get
            end <- IO.monotonic
          yield
            result match
              case Left(NetworkError.Timeout(Protocols.LeiosFetch, _)) => ()
              case other => fail(s"the client did not time out: $other")
            assertEquals(end - start, 60.seconds)
        }
      }
    )
  }

  test("a reply drained after the stop is not given to its request at all") {
    // counted as the callback is called, not as what it gives is run: the node's hashes the body
    // before it gives anything (`LeiosFetchArrival.block`)
    val calls = new AtomicInteger(0)
    Settled(settle =>
      running(
        settle,
        onReply = _ =>
          calls.incrementAndGet()
          IO.unit
      ) { run =>
        for
          _ <- run.offer(1, 2, 3)
          _ <- settle *> run.answer
          before <- run.observed
          handedOn <- IO(calls.get)
          _ <- run.requests.terminate *> settle *> run.answer *> run.answer
          after <- run.observed
          drained <- IO(calls.get)
        yield
          assertEquals(before, (sent(1, 2, 3), Vector(1), None))
          assertEquals(handedOn, 1)
          assertEquals(after, (sent(1, 2, 3) :+ None, Vector(1), Some(Right(()))))
          assertEquals(drained, 1)
      }
    )
  }

  test("a reply already being handled when the client is told to stop is not interrupted") {
    Settled(settle =>
      (Deferred[IO, Unit], Ref.of[IO, Vector[Int]](Vector.empty)).flatMapN { (gate, finished) =>
        running(settle, onReply = n => gate.get *> finished.update(_ :+ n)) { run =>
          for
            _ <- run.offer(1, 2)
            _ <- settle *> run.answer *> settle *> run.requests.terminate *> run.answer
            held <- run.observed
            _ <- gate.complete(())
            ended <- run.observed
            whole <- finished.get
          yield
            assertEquals(held, (sent(1, 2), Vector(1), None))
            assertEquals(ended, (sent(1, 2) :+ None, Vector(1), Some(Right(()))))
            assertEquals(whole, Vector(1))
        }
      }
    )
  }

  test("stop wins over an available job in the same transaction") {
    Settled(settle =>
      running(
        settle,
        before = r => r.offer(NonEmptyVector.one(request(1))) *> r.terminate
      )(
        _.observed.map(seen =>
          assertEquals(seen, (Vector(None), Vector.empty[Int], Some(Right(()))))
        )
      )
    )
  }

  test("a stop before a request queued after it puts MsgDone next on the wire") {
    Settled(settle =>
      running(settle) { run =>
        for
          // the client waits for work, and is woken by the stop with the request behind it
          _ <- settle *> run.requests.terminate *> run.offer(1)
          seen <- run.observed
        yield assertEquals(seen, (Vector(None), Vector.empty[Int], Some(Right(()))))
      }
    )
  }

  test("a client waiting for work ends with the failure of a reply it left outstanding") {
    val fault =
      NetworkError.LeiosFetchInvalidReply(
        LeiosFetchFault.TxsCountMismatch(request(1).point, received = 0, requested = 1)
      )
    Settled(settle =>
      running(settle, onReply = _ => fault.raise[IO, Unit]) { run =>
        for
          _ <- run.offer(1)
          waiting <- run.observed
          _ <- run.answer
          failed <- run.observed
        yield
          assertEquals(waiting, (sent(1), Vector.empty[Int], None))
          assertEquals(failed, (sent(1), Vector(1), Some(Left(fault))))
      }
    )
  }

  test("a client waiting for work ends when a reply it left outstanding is late") {
    Settled.timed(settle =>
      running(settle, LeiosFetchPipelined.Settings(busyTimeout = 60.seconds)) { run =>
        for
          start <- IO.monotonic
          _ <- run.offer(1)
          result <- run.ended.get
          end <- IO.monotonic
        yield
          result match
            case Left(NetworkError.Timeout(Protocols.LeiosFetch, _)) => ()
            case other => fail(s"the client did not time out: $other")
          assertEquals(end - start, 60.seconds)
      }
    )
  }

  test("under any schedule each request is sent once, in order, at most the depth at once") {
    val n = 40
    val depth = 3
    List.range(0, 25).traverse_ { seed =>
      Settled.seeded(Base64.getEncoder.encodeToString(seed.toString.getBytes(US_ASCII)))(settle =>
        running(settle, LeiosFetchPipelined.Settings(depth = depth)) { run =>
          for
            // the offers race the client's sends and collects, and so do the answers
            _ <- (
              List.range(1, n + 1).traverse_(run.offer(_)),
              run.answer.replicateA_(n)
            ).parTupled
            all <- run.observed
            _ <- run.requests.terminate
            ended <- run.observed
            (left, most) <- run.outstanding.get
          yield
            assertEquals(left, 0)
            assert(most <= depth, s"$most outstanding at once")
            assertEquals(all, (sent((1 to n)*), Vector.range(1, n + 1), None))
            assertEquals(ended._1.lastOption, Some(None))
            assertEquals(ended._3, Some(Right(())))
        }
      )
    }
  }
