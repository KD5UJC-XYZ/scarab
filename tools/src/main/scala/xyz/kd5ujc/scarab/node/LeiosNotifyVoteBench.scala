// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.effect.{Deferred, IO, IOApp, Ref, Resource}
import cats.effect.std.{AtomicCell, Queue, Semaphore}
import cats.mtl.{Handle, Raise}
import cats.syntax.all.*
import fs2.concurrent.SignallingRef
import java.lang.management.ManagementFactory
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.codec.{Bytes, Rational}
import xyz.kd5ujc.scarab.consensus.leios.{AnnouncingHeader, LeiosAcquisition, TipCommittee}
import xyz.kd5ujc.scarab.crypto.bls.{
  Committee,
  RbHash,
  Seat,
  SeatId,
  SecretKey,
  Seed,
  VerificationKey,
  Vote,
  Weight
}
import xyz.kd5ujc.scarab.network.{
  Bearer,
  Fibers,
  LeiosNotification,
  LeiosNotifyPipelined,
  LeiosNotifyServer,
  Mux,
  NetworkError,
  Protocols
}
import xyz.kd5ujc.scarab.ledger.LeiosHeader
import xyz.kd5ujc.scarab.node.leiosfetch.Admission
import xyz.kd5ujc.scarab.protocol.{HfcHeader, LeiosNotify}

/** The cost of a vote through the LeiosNotify plumbing (#1349): `votes` signed votes from the
  * node's relay server ([[LeiosNotifyRelay.server]] under [[LeiosNotifyServer.run]]) to its
  * pipelined client ([[LeiosNotifyPipelined.run]]), over an in-memory bearer, the client's handler
  * counting each vote and doing nothing else. The producer offers a vote only for a request the
  * server has counted, so the relay, which drops a vote when the peer holds no credit as the
  * reference's pump does, never drops one; and it keeps at most `window` votes ahead of the
  * handler, so that the client waits for its replies as a client whose handler checks each vote's
  * signature does. Not part of `check`: run it from the tools classpath, with
  * `-Dcats.effect.tracing.mode=none` or without; it prints the median wall and process CPU
  * microseconds per vote, and one signature check's, for scale. It then takes fresh votes into a
  * vote state of their committee, each added in its turn ([[LeiosVotes.add]]) or checked ahead and
  * committed in its turn ([[LeiosVotes.verify]], [[LeiosVotes.commit]]), and prints the wall
  * microseconds per vote of each.
  */
object LeiosNotifyVoteBench extends IOApp.Simple:
  private given LeiosNotify.AnnouncementReader = _ => Right(())

  private val os = ManagementFactory.getOperatingSystemMXBean match
    case bean: com.sun.management.OperatingSystemMXBean => Some(bean)
    case _                                              => None

  private def cpuNanos: IO[Long] = IO.delay(os.fold(0L)(_.getProcessCpuTime))

  /** Every slot begins now, so nothing the bench relays is too old to relay. */
  private val justBegun: BigInt => IO[BigInt] = _ =>
    IO.realTimeInstant.map(LeiosNotifyHandling.picos)

  /** No vote is due before the year 10,000. */
  private val neverDue: xyz.kd5ujc.scarab.protocol.LeiosWord.Word64 => IO[Option[BigInt]] =
    _ => IO.pure(Some(BigInt(10).pow(30)))

  /** The public Leios testnet's announcing header 64849
    * (`fixtures/leios/testnet/headers-notable.tsv`, read from the repository's root), whose copies
    * announce the votes' blocks.
    */
  private val announcingHeader: Either[Throwable, LeiosHeader] =
    Either
      .catchNonFatal(
        java.nio.file.Files.readAllLines(
          java.nio.file.Path.of("fixtures/leios/testnet/headers-notable.tsv")
        )
      )
      .flatMap(lines =>
        (0 until lines.size).iterator
          .map(lines.get(_).split('\t'))
          .collectFirst { case cols if cols(0) == "announcing" => cols(5) }
          .toRight(new IllegalStateException("no announcing header"))
      )
      .flatMap(hex => Bytes.fromHex(hex).leftMap(e => new IllegalStateException(e.message)))
      .flatMap(envelope =>
        HfcHeader.decode(envelope) match
          case Right(HfcHeader.Dijkstra(raw)) =>
            LeiosHeader.decode(raw).leftMap(e => new IllegalStateException(e.message))
          case other => Left(new IllegalStateException(s"unexpected header: $other"))
      )

  /** An announcement of the block `rb`, the `n` th, in an election of its own: the server relays a
    * vote only for a block it announced to the peer ([[LeiosNotifyOutgoing.voting]]).
    */
  private def announcement(header: LeiosHeader, rb: RbHash, n: Int): Option[AnnouncingHeader] =
    AnnouncingHeader.of(header.copy(hash = rb.bytes, slot = header.slot + n))

  private def bytes(n: Int, seed: Int): Bytes =
    Bytes.wrap(Array.tabulate(n)(i => (i * 31 + seed).toByte))

  /** Signed votes of 16 seats for 8 announcing blocks, and the committee of those seats. */
  private val signed: Either[Throwable, (Vector[Vote], Committee)] =
    (for
      keys <- (0 until 16).toVector.traverse(i =>
        Seed.fromBytes(bytes(32, i)).flatMap(SecretKey.generate)
      )
      hashes = (0 until 8).toVector.flatMap(i => RbHash.fromBytes(bytes(32, 100 + i)).toVector)
      votes <- (for
        (k, seat) <- keys.zipWithIndex
        h <- hashes
      yield SeatId.fromInt(seat).flatMap(Vote.sign(k, _, h))).sequence
      vks <- keys.traverse(VerificationKey.derive)
      committee <- Committee.honoured(vks.map(vk => Seat(Weight.zero, Some(vk))))
    yield (votes, committee)).leftMap(e => new IllegalStateException(e.toString))

  /** How the client takes each vote: counted only, added to a vote state in its turn, or checked
    * ahead and committed in its turn.
    */
  private enum Taking derives CanEqual:
    case Counting, Adding, CheckingAhead

  /** Fresh votes of 16 seats for 125 announcing blocks, each needing its signature checked, and the
    * committee they count against.
    */
  private val fresh: Either[Throwable, (Vector[Vote], TipCommittee)] =
    (for
      keys <- (0 until 16).toVector.traverse(i =>
        Seed.fromBytes(bytes(32, i)).flatMap(SecretKey.generate)
      )
      hashes = (0 until 125).toVector.flatMap(i => RbHash.fromBytes(bytes(32, 1000 + i)).toVector)
      votes <- (for
        h <- hashes
        (k, seat) <- keys.zipWithIndex
      yield SeatId.fromInt(seat).flatMap(Vote.sign(k, _, h))).sequence
      vks <- keys.traverse(VerificationKey.derive)
      committee <- Committee.honoured(vks.map(vk => Seat(Weight(Rational(1, 16)), Some(vk))))
    yield (votes, TipCommittee(committee, Weight(Rational(3, 4)))))
      .leftMap(e => new IllegalStateException(e.toString))

  /** Votes `from` to `votes` of `pool` in turn, each once the server has counted a request for it
    * and the window has room for it.
    */
  private def produced(
      counted: Semaphore[IO],
      ahead: Semaphore[IO],
      acquired: Queue[IO, Vote],
      pool: Vector[Vote],
      from: Int,
      votes: Int
  ): IO[Unit] =
    (counted.acquire *> ahead.acquire *> acquired.offer(pool(from % pool.size)) >>
      produced(counted, ahead, acquired, pool, from + 1, votes)).whenA(from < votes)

  /** One round: microseconds of wall and of process CPU per vote. */
  private def round(
      pool: Vector[Vote],
      votes: Int,
      window: Int,
      taking: Taking = Taking.Counting,
      tip: Option[TipCommittee] = None
  ): IO[(Double, Double)] =
    Handle
      .allow[NetworkError] {
        Bearer.inMemory[IO](256).flatMap { (a, b) =>
          (
            Mux.resource(a, Set(Protocols.LeiosNotify), Mux.Config()),
            Mux.resource(b, Set(Protocols.LeiosNotify), Mux.Config(role = Mux.Role.Responder))
          ).tupled.use { (clientMux, serverMux) =>
            for
              ours <- clientMux.channel(Protocols.LeiosNotify)
              theirs <- serverMux.channel(Protocols.LeiosNotify)
              central <- AtomicCell[IO].of(LeiosCentral.empty[IO])
              acquired <- Queue.unbounded[IO, Vote]
              ahead <- Semaphore[IO](window.toLong)
              counted <- Semaphore[IO](0L)
              delivered <- Ref.of[IO, Int](0)
              stop <- Deferred[IO, Unit]
              gate <- SignallingRef.of[IO, Boolean](true)
              replies = LeiosNotifyRelay.server[IO](
                central,
                Resource.eval(Queue.unbounded[IO, LeiosAcquisition]),
                Resource.pure(acquired),
                IO.pure(None),
                justBegun,
                neverDue,
                LeiosAnnouncementAgeLimits.Default
              )
              server <- Fibers
                .scoped[IO, NetworkError, Unit](NetworkError.Defect(_))(
                  replies.use(r => LeiosNotifyServer.run(theirs, countingRequests(r, counted)))
                )
                .start
              state <- LeiosVotes.create[IO](
                IO.pure(Right(tip)),
                IO.pure(_ => true),
                math.max(1, VerificationCache.defaultParallelism / 2)
              )
              taken = (n: Int) =>
                ahead.release.replicateA_(n) *> delivered
                  .updateAndGet(_ + n)
                  .flatMap(d => stop.complete(()).void.whenA(d >= votes))
              conversing = [P] =>
                (handling: LeiosNotifyPipelined.Handling[IO, P]) =>
                  Fibers
                    .scoped[IO, NetworkError, Unit](NetworkError.Defect(_))(
                      LeiosNotifyPipelined.run[IO, P](ours, stop, gate, handling)
                    )
                    .start
              client <- taking match
                case Taking.Counting =>
                  conversing(LeiosNotifyPipelined.Handling.inOrder[IO] {
                    case LeiosNotification.Votes(vs) => taken(vs.size)
                    case _                           => IO.unit
                  })
                case Taking.Adding =>
                  conversing(LeiosNotifyPipelined.Handling.inOrder[IO] {
                    case LeiosNotification.Votes(vs) =>
                      undefective(vs.traverse_(v => state.add(v))) *> taken(vs.size)
                    case _ => IO.unit
                  })
                case Taking.CheckingAhead =>
                  conversing(
                    LeiosNotifyPipelined.Handling[IO, Vector[LeiosVotes.Verified]](
                      {
                        case LeiosNotification.Votes(vs) =>
                          LeiosNotifyPipelined.Prepared.Ahead(
                            vs.traverse(state.verify),
                            vs.map(LeiosVotes.Verified.unread)
                          )
                        case _ => LeiosNotifyPipelined.Prepared.Ready(Vector.empty)
                      },
                      vs => undefective(vs.traverse_(v => state.commit(v))) *> taken(vs.size)
                    )
                  )
              // the votes' blocks announced first, each on a request the server counted, so that
              // the server relays their votes; the client takes the announcements and counts none
              header <- IO.fromEither(announcingHeader)
              _ <- pool
                .map(_.announcingRbHash)
                .distinct
                .zipWithIndex
                .traverse_((rb, n) =>
                  announcement(header, rb, n).traverse_(anc =>
                    counted.acquire *> LeiosCentral.announced(
                      central,
                      IO.pure(ShouldRelay.DoRelay),
                      anc,
                      _ => IO.pure(Admission.Admitted()),
                      IO.unit
                    )
                  )
                )
              (began, cpu) <- (IO.monotonic, cpuNanos).tupled
              producer <- produced(counted, ahead, acquired, pool, 0, votes).start
              _ <- stop.get.timeout(120.seconds)
              (ended, cpuEnd) <- (IO.monotonic, cpuNanos).tupled
              _ <- producer.joinWithNever
              _ <- client.joinWithNever.flatMap(Fibers.land(_))
              _ <- server.joinWithNever.flatMap(Fibers.land(_))
            yield (
              (ended - began).toNanos.toDouble / votes / 1000.0,
              (cpuEnd - cpu).toDouble / votes / 1000.0
            )
          }
        }
      }
      .rescue(e => IO.raiseError(NetworkError.InternalFailure(e)))

  /** The server's replies, each request it counts released to the producer as a credit. */
  private def countingRequests(
      replies: LeiosNotifyServer.Replies[IO],
      counted: Semaphore[IO]
  ): LeiosNotifyServer.Replies[IO] =
    new LeiosNotifyServer.Replies[IO]:
      def requested: IO[LeiosNotifyServer.Requested] =
        replies.requested.flatTap {
          case LeiosNotifyServer.Requested.NotExcessive => counted.release
          case LeiosNotifyServer.Requested.Excessive(_) => IO.unit
        }
      def next: IO[LeiosNotifyServer.Reply] = replies.next
      def poll: IO[Option[LeiosNotifyServer.Reply]] = replies.poll
      def pump: IO[Unit] = replies.pump

  /** A defect of the vote state ends the bench. */
  private def undefective[A](body: Raise[IO, LeiosVotesDefect] ?=> IO[A]): IO[A] =
    Handle
      .allow[LeiosVotesDefect](body)
      .rescue(d => IO.raiseError(new IllegalStateException(s"vote state defect: $d")))

  private def median(xs: List[Double]): Double = xs.sorted.apply(xs.size / 2)

  /** Microseconds of one signature check ([[Vote.verify]]), for scale. */
  private def verifying(pool: Vector[Vote], committee: Committee, n: Int): IO[Double] =
    IO.monotonic.flatMap(began =>
      IO.delay((0 until n).foreach(i => Vote.verify(committee, pool(i % pool.size)))) *>
        IO.monotonic.map(ended => (ended - began).toNanos.toDouble / n / 1000.0)
    )

  def run: IO[Unit] =
    IO.fromEither(signed).flatMap { (pool, committee) =>
      val votes = 20000
      val window = 64
      for
        tracing <- IO.delay(
          Option(System.getProperty("cats.effect.tracing.mode")).getOrElse("default")
        )
        _ <- round(pool, votes, window).replicateA_(2) // warm-up
        samples <- round(pool, votes, window).replicateA(7)
        _ <- verifying(pool, committee, 500) // warm-up
        verify <- verifying(pool, committee, 2000)
        _ <- IO.println(
          f"BENCH leios-notify votes, tracing $tracing, window $window: " +
            f"${median(samples.map(_._1))}%8.2f us wall, ${median(samples.map(_._2))}%8.2f us cpu a vote; " +
            f"one signature check $verify%8.2f us"
        )
        checked <- IO.fromEither(fresh)
        (fresh, tip) = checked
        both = (
          round(fresh, fresh.size, window, Taking.Adding, Some(tip)),
          round(fresh, fresh.size, window, Taking.CheckingAhead, Some(tip))
        ).tupled
        _ <- both // warm-up
        rounds <- both.replicateA(3)
        _ <- IO.println(
          f"BENCH leios-notify votes checked, window $window: one at a time " +
            f"${median(rounds.map(_._1._1))}%8.2f us a vote, checked ahead " +
            f"${median(rounds.map(_._2._1))}%8.2f us a vote, " +
            f"${math.max(1, VerificationCache.defaultParallelism / 2)} checks at once"
        )
      yield ()
    }
