// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.network

import cats.effect.{Deferred, IO, Ref, Resource}
import cats.mtl.Handle
import cats.mtl.syntax.all.*
import cats.effect.testkit.TestControl
import cats.syntax.all.*
import fs2.concurrent.SignallingRef
import munit.ScalaCheckSuite
import org.scalacheck.{Gen, Prop}
import org.scalacheck.Prop.forAll
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.protocol.{Handshake, IncrementalDecoder, ProtocolError, ReferenceBuild}
import xyz.kd5ujc.scarab.protocol.ChainSync.DecodeResult
import scala.concurrent.duration.*

import Peers.*
import Progress.{ChunkBound, MessageReceipt, ReceiveFailure, ReceiveScope, Trailing}

/** [[MuxChannel.recvObserved]], with the cases of the reference's progress adapter
  * (`Test.Ouroboros.Network.Driver.Progress`, ouroboros-network
  * `framework/io-tests/Test/Ouroboros/Network/Driver/Progress.hs` 59-103 at b658ab88), each named
  * by the property it ports. The reference reads a test's chunks from a scripted channel; here a
  * chunk is a batch the channel takes from its ingress queue, so a case that needs its input in
  * several chunks lets the peer send the next part once the receive has taken the last one
  * (`receivedChunk`). The mux never queues an empty SDU, so the reference's empty reads have no
  * counterpart; nor does its byte-representation case (`prop_strictByteInput` in part), as input
  * here is one type of bytes, nor `prop_byteSpanAnnotations`, which tests a codec utility that cuts
  * an annotation's bytes from the input by their offsets (`runWithByteSpan`): Scarab has none, and
  * its decoders take such a slice themselves. Its send-hook cases (`prop_blockedSend`,
  * `prop_cancelledSend`) are in `LeiosFetchPipelinedSuite`, over the client that has the hook.
  */
class ProgressSuite extends FailsOnUncaught with ScalaCheckSuite:
  override def scalaCheckTestParameters =
    super.scalaCheckTestParameters.withMinSuccessfulTests(25)

  private val Protocol = 2

  /** The reference fixture's reply, `MsgResp (Batch values)`. */
  final case class Batch(values: List[Long])

  /** The receive a hook ran for. */
  enum Reply:
    case A, B, Replacement

  enum Hook:
    case Acquired, Await, Chunk, Complete, Failed

  // --- the fixture's codec: `[1, [values]]` in CBOR, as `encodeBatch` (Progress.hs 151-157) ---

  private def word(value: Long): Vector[Byte] =
    if value < 24 then Vector(value.toByte)
    else if value < 256 then Vector(0x18.toByte, value.toByte)
    else Vector(0x19.toByte, (value >> 8).toByte, value.toByte)

  private def encodeReply(values: Long*): Bytes =
    Bytes(
      Vector(0x82.toByte, 0x01.toByte, (0x80 + values.size).toByte) ++ values.toVector
        .flatMap(word)
    )

  private def raw(bytes: Int*): Bytes = Bytes(bytes.toVector.map(_.toByte))

  private enum Parse[+A]:
    case More
    case Bad
    case Got(value: A, next: Int)

    def flatMap[B](f: (A, Int) => Parse[B]): Parse[B] = this match
      case More             => More
      case Bad              => Bad
      case Got(value, next) => f(value, next)

  /** A CBOR head of major type `major` at `at`: its argument and the offset after it. */
  private def head(bytes: Bytes, at: Int, major: Int): Parse[Long] =
    bytes.lift(at).map(_ & 0xff) match
      case None                       => Parse.More
      case Some(b) if b >> 5 != major => Parse.Bad
      case Some(b) =>
        val info = b & 0x1f
        if info < 24 then Parse.Got(info.toLong, at + 1)
        else if info == 24 || info == 25 then
          val width = if info == 24 then 1 else 2
          bytes.bigEndian(at + 1, width).fold(Parse.More)(Parse.Got(_, at + 1 + width))
        else Parse.Bad

  private def words(bytes: Bytes, at: Int, count: Long, acc: List[Long]): Parse[List[Long]] =
    if count == 0 then Parse.Got(acc.reverse, at)
    else head(bytes, at, 0).flatMap((value, next) => words(bytes, next, count - 1, value :: acc))

  private def decodeBatch(bytes: Bytes): DecodeResult[Batch] =
    val parsed =
      head(bytes, 0, 4).flatMap { (outer, a) =>
        head(bytes, a, 0).flatMap { (tag, b) =>
          if outer != 2 || tag != 1 then Parse.Bad
          else
            head(bytes, b, 4).flatMap { (count, c) =>
              if count <= 0 || count > 8 then Parse.Bad else words(bytes, c, count, Nil)
            }
        }
      }
    parsed match
      case Parse.More              => DecodeResult.NeedMore
      case Parse.Bad               => DecodeResult.Failed(ProtocolError.ExpectedTag)
      case Parse.Got(values, next) => DecodeResult.Decoded(Batch(values), next)

  private val batch: IncrementalDecoder[Batch] = PrefixDecoders.restarting(decodeBatch)

  // --- scopes and the channel pair ---

  private def limited(bytes: Long): Progress.MessageLimit =
    Progress.MessageLimit.from(bytes).fold(e => fail(s"invalid limit $e"), identity)

  /** An observed receive with no time limit. */
  extension (channel: MuxChannel[IO])
    private def receive[A](
        limit: Long,
        observer: Progress.Observer[IO],
        acquire: IO[ReceiveScope[IO]]
    )(decoder: IncrementalDecoder[A])(using Handle[IO, NetworkError]): IO[A] =
      channel.recvObserved(
        limited(limit),
        observer,
        acquire,
        ProtocolDeadline.Unbounded,
        "unbounded"
      )(
        decoder
      )

  private val quiet: ReceiveScope[IO] =
    ReceiveScope(IO.unit, IO.unit, (_, _) => IO.unit, _ => IO.unit)

  private def bound(bytes: Long): ChunkBound =
    ChunkBound.from(bytes).fold(e => fail(s"invalid bound $e"), identity)

  /** Run the receiving side against the sending side on a linked pair: the sender runs until the
    * receiver ends, which cancels it. The receiver's typed failure is its value.
    */
  private def exchange[A](
      receiver: MuxChannel[IO] => Handle[IO, NetworkError] ?=> IO[A],
      sender: MuxChannel[IO] => Net ?=> IO[Unit],
      client: Mux.Config = Mux.Config()
  ): IO[Either[NetworkError, A]] =
    typed {
      linked(Set(Protocol, 3), client = client).use { (c, s) =>
        (c.channel(Protocol), s.channel(Protocol)).tupled.flatMap { (cc, sc) =>
          IO.race(sender(sc) *> IO.never[Either[NetworkError, A]], typed(receiver(cc)))
            .map(_.merge)
        }
      }
    }.map(_.flatten)

  private def observer(limit: Long = 4096): IO[Progress.Observer[IO]] =
    Progress.Observer[IO](bound(limit))

  // --- prop_capturedScope (Progress.hs 186-208) ---

  test("a receive keeps the scope it acquired, whatever is installed later"):
    for
      completions <- Ref[IO].of(Vector.empty[Reply])
      installed <- Ref[IO].of(Reply.A)
      firstChunk <- Deferred[IO, Unit]
      scope = (name: Reply) =>
        quiet.copy(
          awaiting = installed.set(Reply.Replacement),
          receivedChunk = firstChunk.complete(()).void,
          complete = (_, _) => completions.update(_ :+ name)
        )
      result <- observer().flatMap { obs =>
        exchange(
          c =>
            for
              _ <- installed.set(Reply.A)
              a <- c.receive(1024, obs, installed.get.map(scope))(batch)
              _ <- installed.set(Reply.B)
              b <- c.receive(1024, obs, installed.get.map(scope))(batch)
            yield List(a, b),
          s =>
            s.send(raw(0x82, 0x01, 0x82, 0x18)) *> firstChunk.get *>
              s.send(raw(0x18, 0x18, 0x19) ++ encodeReply(3))
        )
      }
      completed <- completions.get
    yield
      assertEquals(result, Right(List(Batch(List(24, 25)), Batch(List(3)))))
      assertEquals(completed, Vector(Reply.A, Reply.B))

  // --- prop_coalesced (Progress.hs 210-237) ---

  test("coalesced replies retain separate scopes and receipts"):
    val first = raw(0x82, 0x01, 0x81, 0x18, 0x01)
    for
      receipts <- Ref[IO].of(Vector.empty[(Reply, Long, Trailing)])
      chunks <- Ref[IO].of(0)
      scope = (name: Reply) =>
        quiet.copy(
          receivedChunk = chunks.update(_ + 1),
          complete = (receipt, left) => receipts.update(_ :+ (name, receipt.bytes, left))
        )
      result <- observer().flatMap { obs =>
        exchange(
          c =>
            (
              c.receive(1024, obs, IO.pure(scope(Reply.A)))(batch),
              c.receive(1024, obs, IO.pure(scope(Reply.B)))(batch)
            ).tupled,
          s => s.send(first ++ encodeReply(7, 8))
        )
      }
      observed <- receipts.get
      count <- chunks.get
    yield
      assertEquals(result, Right((Batch(List(1)), Batch(List(7, 8)))))
      assertEquals(
        observed,
        Vector((Reply.A, 5L, Trailing.Buffered), (Reply.B, 5L, Trailing.Empty))
      )
      assertEquals(count, 1)

  // --- prop_strictByteInput (Progress.hs 239-290), its read times and sizes ---

  test("a reply decoded from input an earlier reply left keeps that input's read time"):
    val wire = raw(0x82, 0x01, 0x81, 0x18, 0x01) ++ encodeReply(7, 8)
    for
      receipts <- Ref[IO].of(Vector.empty[(Reply, MessageReceipt, Trailing)])
      chunks <- Ref[IO].of(0)
      firstChunk <- Deferred[IO, Unit]
      scope = (name: Reply) =>
        quiet.copy(
          receivedChunk = chunks.update(_ + 1) *> firstChunk.complete(()).void,
          complete = (receipt, left) => receipts.update(_ :+ (name, receipt, left))
        )
      result <- observer().flatMap { obs =>
        exchange(
          c =>
            (
              c.receive(1024, obs, IO.pure(scope(Reply.A)))(batch),
              c.receive(1024, obs, IO.pure(scope(Reply.B)))(batch)
            ).tupled,
          s => s.send(wire.take(2)) *> firstChunk.get *> s.send(wire.drop(2))
        )
      }
      terminal <- receipts.get
      count <- chunks.get
    yield
      assertEquals(result, Right((Batch(List(1)), Batch(List(7, 8)))))
      terminal match
        case Vector((Reply.A, ra, Trailing.Buffered), (Reply.B, rb, Trailing.Empty)) =>
          assertEquals(rb.observedAt, ra.observedAt)
          assertEquals(List(ra.bytes, rb.bytes), List(5L, 5L))
        case other => fail(s"receipts $other")
      assertEquals(count, 2)

  // --- prop_trailingReadTimes (Progress.hs 351-426) ---

  test("the channel preserves read times across trailing replies"):
    val first = raw(0x82, 0x01, 0x81, 0x18, 0x01)
    // the reference's tracer takes 10 ms over each message it is told of, as the simulated clock
    // does here between the two receives
    Settled.advanced((_, advance) =>
      for
        hooks <- Ref[IO].of(Vector.empty[(Reply, Hook)])
        terminals <- Ref[IO].of(Vector.empty[(Reply, FiniteDuration, FiniteDuration, Trailing)])
        note = (name: Reply, hook: Hook) => hooks.update(_ :+ (name, hook))
        scope = (name: Reply) =>
          quiet.copy(
            awaiting = note(name, Hook.Await),
            receivedChunk = note(name, Hook.Chunk),
            complete = (receipt, left) =>
              IO.monotonic.flatMap(decodedAt =>
                note(name, Hook.Complete) *>
                  terminals.update(_ :+ (name, receipt.observedAt, decodedAt, left))
              ),
            failed = _ => IO.raiseError(new AssertionError("valid fixture failed"))
          )
        acquire = (name: Reply) => note(name, Hook.Acquired).as(scope(name))
        result <- observer().flatMap { obs =>
          exchange(
            c =>
              (
                c.receive(1024, obs, acquire(Reply.A))(batch) <* advance(10.millis),
                c.receive(1024, obs, acquire(Reply.B))(batch)
              ).tupled,
            s => s.send(first ++ encodeReply(7, 8))
          )
        }
        completedAt <- terminals.get
        called <- hooks.get
      yield
        assertEquals(result, Right((Batch(List(1)), Batch(List(7, 8)))))
        completedAt match
          case Vector((Reply.A, ta, da, Trailing.Buffered), (Reply.B, tb, db, Trailing.Empty)) =>
            assertEquals(tb, ta)
            assert(ta <= da && da < db, s"$ta $da $db")
          case other => fail(s"terminals $other")
        assertEquals(
          called,
          Vector(
            (Reply.A, Hook.Acquired),
            (Reply.A, Hook.Await),
            (Reply.A, Hook.Chunk),
            (Reply.A, Hook.Complete),
            (Reply.B, Hook.Acquired),
            (Reply.B, Hook.Complete)
          )
        )
    )

  // --- prop_readAhead (Progress.hs 428-449) ---

  /** `batch`, which, having decoded its message, asks for one more input before it answers. */
  private val readAhead: IncrementalDecoder[Batch] =
    new IncrementalDecoder[Batch]:
      type Cursor = Option[(Batch, Int, Int)]
      def initial: Cursor = None
      def resume(cursor: Cursor, input: Bytes): (Cursor, DecodeResult[Batch]) =
        cursor match
          case Some((value, end, seen)) if input.size > seen =>
            (cursor, DecodeResult.Decoded(value, end))
          case Some(_) => (cursor, DecodeResult.NeedMore)
          case None =>
            decodeBatch(input) match
              case DecodeResult.Decoded(value, end) =>
                (Some((value, end, input.size)), DecodeResult.NeedMore)
              case other => (None, other)

  test("a decoder which reads past its message's end fails the receive"):
    for
      failed <- Ref[IO].of(Vector.empty[ReceiveFailure])
      firstChunk <- Deferred[IO, Unit]
      scope = quiet.copy(
        receivedChunk = firstChunk.complete(()).void,
        failed = cause => failed.update(_ :+ cause)
      )
      result <- observer().flatMap { obs =>
        exchange(
          c => c.receive(1024, obs, IO.pure(scope))(readAhead),
          s => s.send(encodeReply(1)) *> firstChunk.get *> s.send(encodeReply(2))
        )
      }
      failures <- failed.get
    yield
      val invalid = NetworkError.IllegalTransition(
        Protocol,
        NetworkError.RuntimeViolation.InvalidProgressTrailing
      )
      assertEquals(result, Left(invalid))
      assertEquals(failures, Vector(ReceiveFailure.Raised(invalid)))

  // --- prop_malformedTail (Progress.hs 505-535) ---

  test("a malformed tail is reported to the original scope"):
    for
      terminals <- Ref[IO].of(Vector.empty[Reply])
      failed <- Ref[IO].of(Vector.empty[Reply])
      installed <- Ref[IO].of(Reply.A)
      scope = (name: Reply) =>
        quiet.copy(
          receivedChunk = installed.set(Reply.Replacement),
          complete = (_, _) => terminals.update(_ :+ name),
          failed = _ => failed.update(_ :+ name)
        )
      result <- observer().flatMap { obs =>
        exchange(
          c =>
            installed.set(Reply.A) *>
              c.receive(1024, obs, installed.get.map(scope))(batch) *>
              installed.set(Reply.B) *>
              c.receive(1024, obs, installed.get.map(scope))(batch),
          s => s.send(raw(0x82, 0x01, 0x82, 0x01, 0xff))
        )
      }
      t <- terminals.get
      f <- failed.get
    yield
      assertEquals(result, Left(NetworkError.Decode(Protocol, ProtocolError.ExpectedTag)))
      assertEquals(t, Vector.empty)
      assertEquals(f, Vector(Reply.A))

  // --- prop_fragmentation (Progress.hs 574-602) ---

  /** The wire cut at the given lengths, the last part the rest; empty parts are not sent. */
  private def splitAtCuts(cuts: List[Int], bytes: Bytes): List[Bytes] = cuts match
    case Nil => List(bytes)
    case n :: rest =>
      bytes.take(n.min(bytes.size)) :: splitAtCuts(rest, bytes.drop(n.min(bytes.size)))

  private val cutsGen: Gen[List[Int]] = Gen.listOf(Gen.choose(0, 8))

  /** The non-empty parts, each sent once the receive has taken the one before it, so that each is a
    * chunk of its own, as each cut is a read of the reference's scripted channel
    * (`fixedInputChannel`, Progress.hs 583-602 at b658ab88).
    */
  private def sendCuts(s: MuxChannel[IO], parts: List[Bytes], chunks: SignallingRef[IO, Int])(using
      Net
  ): IO[Unit] =
    parts
      .filter(_.size > 0)
      .zipWithIndex
      .traverse_((part, i) => chunks.waitUntil(_ >= i) *> s.send(part))

  property("generated fragmentation preserves messages and receipts"):
    forAll(cutsGen) { cuts =>
      val wire = encodeReply(24, 25) ++ encodeReply(1)
      val parts = splitAtCuts(cuts, wire)
      val (result, observed, chunked) = (for
        receipts <- Ref[IO].of(Vector.empty[(Reply, Long)])
        chunks <- SignallingRef[IO].of(0)
        scope = (name: Reply) =>
          quiet.copy(
            receivedChunk = chunks.update(_ + 1),
            complete = (receipt, _) => receipts.update(_ :+ (name, receipt.bytes))
          )
        result <- observer().flatMap { obs =>
          exchange(
            c =>
              (
                c.receive(1024, obs, IO.pure(scope(Reply.A)))(batch),
                c.receive(1024, obs, IO.pure(scope(Reply.B)))(batch)
              ).tupled,
            s => sendCuts(s, parts, chunks)
          )
        }
        observed <- receipts.get
        chunked <- chunks.get
      yield (result, observed, chunked))
        .timeout(5.seconds)
        .unsafeRunSync()
      Prop(
        result == Right((Batch(List(24, 25)), Batch(List(1)))) &&
          observed == Vector((Reply.A, 7L), (Reply.B, 4L)) &&
          chunked == parts.count(_.size > 0)
      ) :| s"$cuts $result $observed $chunked"
    }

  // --- the receive's outcome: Outcome and receiveOutcome (Progress.hs 604-623) ---

  final case class Outcome(
      result: Either[NetworkError, Batch],
      chunks: Int,
      failures: Vector[ReceiveFailure],
      terminals: Int
  )

  /** One reply received with a fresh observer, the peer sending `sender`; the scope counts its
    * callbacks, and the sender can wait for the count of the receive's chunks.
    */
  private def receiveOutcome(
      protocolLimit: Int,
      inputLimit: Long,
      sender: (MuxChannel[IO], SignallingRef[IO, Int]) => Net ?=> IO[Unit]
  ): IO[Outcome] =
    for
      chunks <- SignallingRef[IO].of(0)
      failed <- Ref[IO].of(Vector.empty[ReceiveFailure])
      completed <- Ref[IO].of(0)
      scope = quiet.copy(
        receivedChunk = chunks.update(_ + 1),
        failed = cause => failed.update(_ :+ cause),
        complete = (_, _) => completed.update(_ + 1)
      )
      result <- observer(inputLimit).flatMap { obs =>
        exchange(
          c => c.receive(protocolLimit, obs, IO.pure(scope))(batch),
          s => sender(s, chunks)
        )
      }
      outcome <- (chunks.get, failed.get, completed.get).mapN(Outcome(result, _, _, _))
    yield outcome

  /** The receive failed with `expected`, told its scope so once, and never completed. */
  private def failedReceive(expected: NetworkError, outcome: Outcome): Unit =
    assertEquals(outcome.result, Left(expected), outcome)
    assertEquals(outcome.failures, Vector(ReceiveFailure.Raised(expected)), outcome)
    assertEquals(outcome.terminals, 0, outcome)

  // --- prop_receiveBounds (Progress.hs 641-658) ---

  test("protocol and input-chunk bounds fail the receive"):
    val wire = encodeReply(24, 25) ++ encodeReply(3)
    for
      // the protocol limit is one byte short of the seven-byte reply
      sized <- receiveOutcome(6, 4096, (s, _) => s.send(wire))
      chunked <- receiveOutcome(1024, 2, (s, _) => s.send(wire))
    yield
      failedReceive(NetworkError.IngressLimit(Protocol, 7), sized)
      assertEquals(sized.chunks, 1)
      failedReceive(
        NetworkError.IllegalTransition(
          Protocol,
          NetworkError.RuntimeViolation.ProgressInputLimit(11, 2)
        ),
        chunked
      )
      assertEquals(chunked.chunks, 0)

  // --- prop_oversizedSplits (Progress.hs 660-670) ---

  property("an oversized reply exceeds the size limit however it is split"):
    forAll(cutsGen) { cuts =>
      val wire = encodeReply(24, 25) ++ encodeReply(3)
      val outcomes = List(5, 6)
        .traverse(limit =>
          receiveOutcome(limit, 4096, (s, chunks) => sendCuts(s, splitAtCuts(cuts, wire), chunks))
        )
        .unsafeRunSync()
      Prop(outcomes.forall { outcome =>
        outcome.terminals == 0 && outcome.failures.size == 1 && (outcome.result match
          case Left(NetworkError.IngressLimit(Protocol, _)) => true
          case _                                            => false)
      }) :| s"$cuts $outcomes"
    }

  // --- prop_outgrownReply (Progress.hs 672-696) ---

  test("a reply that outgrows its size limit fails before the next read"):
    val oneByte = encodeReply(24, 25).value.map(b => Bytes(Vector(b)))
    for
      // nothing else is sent: only the size limit can end this receive
      waiting <- receiveOutcome(2, 4096, (s, _) => s.send(raw(0x82, 0x01, 0x82)))
      // one-byte reads within a one-byte chunk bound: the second read outgrows the limit
      fragmented <- receiveOutcome(
        1,
        1,
        (s, read) =>
          oneByte.zipWithIndex.traverse_ { (b, i) =>
            read.waitUntil(_ >= i) *> s.send(b)
          }
      )
    yield
      failedReceive(NetworkError.IngressLimit(Protocol, 3), waiting)
      assertEquals(waiting.chunks, 1)
      failedReceive(NetworkError.IngressLimit(Protocol, 2), fragmented)
      assertEquals(fragmented.chunks, 2)

  // --- prop_scopeFailure (Progress.hs 698-712) ---

  test("a failed scope acquisition surfaces unchanged and reaches no scope"):
    val failure = new IllegalStateException("no scope for this reply")
    exchange(
      c =>
        observer().flatMap { obs =>
          c.receive(1024, obs, IO.raiseError[ReceiveScope[IO]](failure))(batch)
            .attempt
            // nothing was read: the reply is still there for the next receive
            .flatMap(first => c.receive(1024, obs, IO.pure(quiet))(batch).map((first, _)))
        },
      s => s.send(encodeReply(1))
    ).map(result => assertEquals(result, Right((Left(failure), Batch(List(1))))))

  test("a failed scope acquisition forgets the input the observer knew"):
    val failure = new IllegalStateException("no scope for this reply")
    exchange(
      c =>
        observer().flatMap { obs =>
          for
            _ <- c.receive(1024, obs, IO.pure(quiet))(batch)
            kept <- obs.get
            second <- c
              .receive(1024, obs, IO.raiseError[ReceiveScope[IO]](failure))(batch)
              .attempt
            after <- obs.get
          yield (kept.received, second, after)
        },
      s => s.send(raw(0x82, 0x01, 0x81, 0x18, 0x01) ++ encodeReply(7, 8))
    ).map(result => assertEquals(result, Right((5L, Left(failure), Progress.ObserverState.empty))))

  // A cancellation can interrupt the scope's acquisition; no scope was registered, so no callback
  // runs, and the observer forgets its input (`progressDriverWithLimits` and `recvFailed`,
  // Driver/Progress.hs 138-143 and 315-330 at b658ab88). The cancellation is requested inside an
  // acquisition that masks itself, so it takes effect as the acquisition ends.
  test("a cancellation as the scope is acquired reaches no scope and forgets the input"):
    exchange(
      c =>
        for
          obs <- observer()
          failed <- Ref[IO].of(Vector.empty[ReceiveFailure])
          scope = quiet.copy(failed = cause => failed.update(_ :+ cause))
          _ <- c.receive(1024, obs, IO.pure(scope))(batch)
          kept <- obs.get
          acquire = IO.uncancelable(_ => IO.canceled).as(scope)
          outcome <- c.receive(1024, obs, acquire)(batch).start.flatMap(_.join)
          after <- obs.get
          failures <- failed.get
        yield (kept.received, outcome.isCanceled, after, failures),
      s => s.send(raw(0x82, 0x01, 0x81, 0x18, 0x01) ++ encodeReply(7, 8))
    ).map(result =>
      assertEquals(result, Right((5L, true, Progress.ObserverState.empty, Vector.empty)))
    )

  // --- prop_callbackFailures (Progress.hs 714-728) ---

  test("callback exceptions abort the receive once"):
    List(Hook.Await, Hook.Chunk, Hook.Complete).traverse_ { phase =>
      val rejected = new IllegalStateException("consumer rejected input")
      for
        failed <- Ref[IO].of(Vector.empty[ReceiveFailure])
        reject = (at: Hook) => IO.raiseError(rejected).whenA(phase == at)
        scope = ReceiveScope[IO](
          reject(Hook.Await),
          reject(Hook.Chunk),
          (_, _) => reject(Hook.Complete),
          cause => failed.update(_ :+ cause)
        )
        result <- observer().flatMap { obs =>
          exchange(
            c => (c.receive(1024, obs, IO.pure(scope))(batch).attempt, obs.get).tupled,
            s => s.send(encodeReply(1, 2))
          )
        }
        failures <- failed.get
      yield
        // the failed receive's input is forgotten (`recvFailed`, Driver/Progress.hs 319-330)
        assertEquals(result, Right((Left(rejected), Progress.ObserverState.empty)), phase)
        assertEquals(failures, Vector(ReceiveFailure.Defect(rejected)), phase)
    }

  // --- prop_asyncBoundaries (Progress.hs 730-751) ---

  test("cancellation cleans up every receive boundary once"):
    List(Hook.Await, Hook.Chunk, Hook.Complete).traverse_ { phase =>
      for
        entered <- Deferred[IO, Unit]
        failed <- Ref[IO].of(Vector.empty[ReceiveFailure])
        completed <- Ref[IO].of(0)
        pause = (at: Hook) => (entered.complete(()) *> IO.never[Unit]).whenA(phase == at)
        scope = ReceiveScope[IO](
          pause(Hook.Await),
          pause(Hook.Chunk),
          (_, _) => pause(Hook.Complete) *> completed.update(_ + 1),
          cause => failed.update(_ :+ cause)
        )
        _ <- observer().flatMap { obs =>
          exchange(
            c =>
              typed(c.receive(1024, obs, IO.pure(scope))(batch)).start
                .flatMap(receiver => entered.get *> receiver.cancel),
            s => s.send(encodeReply(1, 2))
          )
        }
        failures <- failed.get
        terminals <- completed.get
      yield
        assertEquals(failures, Vector(ReceiveFailure.Cancelled), phase)
        assertEquals(terminals, 0, phase)
    }

  // --- prop_fatalTimeout (Progress.hs 753-765) ---

  /** One receive of a reply that never comes, under `deadline` or within `outer`, its scope
    * acquired by `acquire`: the caller's result and what the scope was told.
    */
  private def stalled(
      deadline: ProtocolDeadline,
      outer: Handle[IO, NetworkError] ?=> IO[Batch] => IO[Batch],
      acquire: ReceiveScope[IO] => IO[ReceiveScope[IO]]
  ): IO[(Either[NetworkError, Batch], Vector[ReceiveFailure])] =
    for
      failed <- Ref[IO].of(Vector.empty[ReceiveFailure])
      scope = quiet.copy(failed = cause => failed.update(_ :+ cause))
      result <- observer().flatMap { obs =>
        exchange(
          c => outer(c.recvObserved(limited(1024), obs, acquire(scope), deadline, "busy")(batch)),
          _ => IO.unit
        )
      }
      failures <- failed.get
    yield (result, failures)

  test("the receive's time limit aborts a stalled response, and its scope hears the same timeout"):
    val timeout = NetworkError.Timeout(Protocol, "busy")
    TestControl
      .executeEmbed(stalled(ProtocolDeadline.After(20.millis), identity, IO.pure))
      .map(result => assertEquals(result, (Left(timeout), Vector(ReceiveFailure.Raised(timeout)))))

  test("the time limit does not count the scope's acquisition"):
    // on the virtual clock: the acquisition is released after 30 ms, more than the limit, and the
    // limit then bounds the reply's own wait, 20 ms
    val timeout = NetworkError.Timeout(Protocol, "busy")
    for
      acquired <- Deferred[IO, Unit]
      control <- TestControl.execute(
        stalled(ProtocolDeadline.After(20.millis), identity, acquired.get.as(_))
      )
      _ <- control.tick
      _ <- control.advanceAndTick(30.millis)
      _ <- acquired.complete(())
      _ <- control.tick
      waiting <- control.results
      _ <- control.advanceAndTick(19.millis)
      stillWaiting <- control.results
      _ <- control.advanceAndTick(1.millis)
      ended <- control.results
    yield
      assertEquals(waiting, None)
      assertEquals(stillWaiting, None)
      assertEquals(
        ended,
        Some(
          cats.effect.Outcome
            .Succeeded[cats.Id, Throwable, (Either[NetworkError, Batch], Vector[ReceiveFailure])](
              (Left(timeout), Vector(ReceiveFailure.Raised(timeout)))
            )
        )
      )

  test("a time limit outside the receive cancels it, and its scope hears a cancellation"):
    val timeout = NetworkError.Timeout(Protocol, "outer")
    TestControl
      .executeEmbed(
        stalled(ProtocolDeadline.Unbounded, Timed.within(20.millis, Protocol, "outer")(_), IO.pure)
      )
      .map(result => assertEquals(result, (Left(timeout), Vector(ReceiveFailure.Cancelled))))

  // --- prop_inputBoundaries (Progress.hs 784-830) ---

  test("overlapping receives on one observer take turns, and each scope hears its own failure"):
    // one reply at a time (progress-driver.md 80-92 at b658ab88): a receive asked for while another
    // waits acquires its scope only once that one has ended, so its timeout reaches its own scope
    enum Event derives CanEqual:
      case Acquired(reply: Reply)
      case Failed(reply: Reply, cause: ReceiveFailure)
      case Completed(reply: Reply)
    val timeout = NetworkError.Timeout(Protocol, "busy")
    val program =
      for
        events <- Ref[IO].of(Vector.empty[Event])
        waiting <- Deferred[IO, Unit]
        turn <- Deferred[IO, Unit]
        note = (event: Event) => events.update(_ :+ event)
        scope = (name: Reply) =>
          quiet.copy(
            complete = (_, _) => note(Event.Completed(name)),
            failed = cause => note(Event.Failed(name, cause))
          )
        receives <- observer().flatMap { obs =>
          exchange(
            c =>
              for
                first <- typed(
                  c.recvObserved(
                    limited(1024),
                    obs,
                    note(Event.Acquired(Reply.A)) *> waiting.complete(()).as(scope(Reply.A)),
                    ProtocolDeadline.After(20.millis),
                    "busy"
                  )(batch)
                ).start
                _ <- waiting.get
                second <- typed(
                  c.receive(1024, obs, note(Event.Acquired(Reply.B)).as(scope(Reply.B)))(batch)
                ).start
                a <- first.joinWithNever
                _ <- turn.complete(())
                b <- second.joinWithNever
              yield (a, b),
            s => turn.get *> s.send(encodeReply(7))
          )
        }
        seen <- events.get
      yield (receives, seen)
    TestControl.executeEmbed(program).map { (receives, seen) =>
      assertEquals(receives, Right((Left(timeout), Right(Batch(List(7))))))
      assertEquals(
        seen,
        Vector(
          Event.Acquired(Reply.A),
          Event.Failed(Reply.A, ReceiveFailure.Raised(timeout)),
          Event.Acquired(Reply.B),
          Event.Completed(Reply.B)
        )
      )
    }

  test("chunk and await hooks bracket fragmented decoding"):
    for
      events <- Ref[IO].of(Vector.empty[Hook])
      terminalTimes <- Ref[IO].of(Vector.empty[(FiniteDuration, FiniteDuration)])
      chunkTimes <- Ref[IO].of(Vector.empty[FiniteDuration])
      protectedNow <- Ref[IO].of(false)
      chunked <- SignallingRef[IO].of(0)
      note = (event: Hook) => events.update(_ :+ event)
      scope = ReceiveScope[IO](
        note(Hook.Await) *> protectedNow.set(false),
        note(Hook.Chunk) *> IO.monotonic.flatMap(now =>
          protectedNow.set(true) *> chunkTimes.update(_ :+ now)
        ) *> chunked.update(_ + 1),
        (receipt, _) =>
          protectedNow.get.flatMap(active =>
            IO.raiseError(new AssertionError("completion had no protection")).unlessA(active)
          ) *> note(Hook.Complete) *> IO.monotonic.flatMap(now =>
            terminalTimes.update(_ :+ (receipt.observedAt, now))
          ),
        _ => IO.unit
      )
      // a consumer protects local decoding from the scope's acquisition
      acquire = note(Hook.Acquired) *> protectedNow.set(true).as(scope)
      result <- observer().flatMap { obs =>
        exchange(
          c => c.receive(1024, obs, acquire)(batch),
          s =>
            s.send(raw(0x82, 0x01, 0x83, 0x01, 0x18)) *> chunked.waitUntil(_ >= 1) *>
              s.send(raw(0x18, 0x18, 0x19))
        )
      }
      observed <- events.get
      terminals <- terminalTimes.get
      chunks <- chunkTimes.get
    yield
      assertEquals(result, Right(Batch(List(1, 24, 25))))
      assertEquals(
        observed,
        Vector(Hook.Acquired, Hook.Await, Hook.Chunk, Hook.Await, Hook.Chunk, Hook.Complete)
      )
      (chunks, terminals) match
        case (Vector(_, lastRead), Vector((receipt, completedAt))) =>
          assert(lastRead <= receipt && receipt <= completedAt, s"$chunks $terminals")
        case other => fail(s"times $other")

  // --- prop_emptyReads (Progress.hs 832-847): the end of the input reports no chunk ---

  test("the connection's end reports no chunk and fails the receive"):
    val reason = NetworkError.BearerClosed(NetworkError.Closure.Aborted)
    for
      hooks <- Ref[IO].of(Vector.empty[Hook])
      waiting <- Deferred[IO, Unit]
      note = (hook: Hook) => hooks.update(_ :+ hook)
      scope = quiet.copy(
        awaiting = note(Hook.Await) *> waiting.complete(()).void,
        receivedChunk = note(Hook.Chunk),
        failed = _ => note(Hook.Failed)
      )
      result <- typed {
        linked(Set(Protocol)).use { (c, _) =>
          (c.channel(Protocol), observer()).tupled.flatMap { (cc, obs) =>
            (
              typed(cc.receive(1024, obs, IO.pure(scope))(batch)),
              waiting.get *> c.abort(reason)
            ).parTupled
              .map(_._1)
          }
        }
      }.map(_.flatten)
      called <- hooks.get
    yield
      assertEquals(result, Left(reason))
      assertEquals(called, Vector(Hook.Await, Hook.Failed))

  // --- prop_chunkBounds (Progress.hs 555-572) ---

  test("the input-chunk bound is positive and below ChunkBound.Max"):
    assertEquals(
      List(0L, ChunkBound.Max, Long.MaxValue, -1L).map(ChunkBound.from),
      List(0L, ChunkBound.Max, Long.MaxValue, -1L).map(b => Left(Progress.InvalidChunkBound(b)))
    )
    exchange(
      c => observer(ChunkBound.Max - 1).flatMap(obs => c.receive(1024, obs, IO.pure(quiet))(batch)),
      s => s.send(encodeReply(1))
    ).map(result => assertEquals(result, Right(Batch(List(1)))))

  // --- prop_fixedWidthBounds (Progress.hs 856-878) ---

  test("the largest protocol limits compare without wrapping"):
    // the widest limit, and one just above the Word32 range, which narrowed to 32 bits would wrap
    // to 5 and refuse the seven-byte reply
    List(Long.MaxValue, (1L << 32) + 5).traverse_ { limit =>
      for
        receipts <- Ref[IO].of(Vector.empty[Long])
        scope = quiet.copy(complete = (receipt, _) => receipts.update(_ :+ receipt.bytes))
        result <- observer(11).flatMap { obs =>
          exchange(
            c =>
              c.recvObserved(
                limited(limit),
                obs,
                IO.pure(scope),
                ProtocolDeadline.After(1.second),
                "busy"
              )(
                batch
              ),
            s => s.send(encodeReply(24, 25) ++ encodeReply(3))
          )
        }
        terminal <- receipts.get
      yield
        assertEquals(result, Right(Batch(List(24, 25))), limit)
        assertEquals(terminal, Vector(7L), limit)
    }

  test("a reply's size limit is never negative, and never above the largest buffer"):
    List(-1L, Int.MinValue.toLong - 1, Long.MinValue).foreach(bytes =>
      assertEquals(
        Progress.MessageLimit.from(bytes).map(_.bytes),
        Left(Progress.InvalidMessageLimit(bytes))
      )
    )
    assertEquals(limited(0).bytes, 0)
    assertEquals(limited(Long.MaxValue).bytes, Int.MaxValue - 8)

  // --- the channel's own chunk: one ingress batch ---

  for (build, ingress) <- List(
      "11.1" -> IngressLimits.nodeToNode(ReferenceBuild.Release11_1),
      "Leios" -> IngressLimits.nodeToNode(ReferenceBuild.Leios)
    )
  do
    test(s"a batch of several SDUs taken at once is one chunk of their payload ($build)"):
      batchOfSdus(ingress)

  private def batchOfSdus(ingress: IngressLimits.Ingress) =
    val reply = encodeReply(300, 301, 302, 303, 304, 305, 306, 307)
    for
      chunks <- Ref[IO].of(Vector.empty[Hook])
      receipts <- Ref[IO].of(Vector.empty[Long])
      scope = quiet.copy(
        awaiting = chunks.update(_ :+ Hook.Await),
        receivedChunk = chunks.update(_ :+ Hook.Chunk),
        complete = (receipt, _) => receipts.update(_ :+ receipt.bytes)
      )
      result <- typed {
        linked(
          Set(Protocol, 3),
          client = Mux.Config(sduSize = 5, ingress = ingress),
          server = Mux.Config(role = Mux.Role.Responder, sduSize = 5, ingress = ingress)
        ).use { (c, s) =>
          for
            cc <- c.channel(Protocol)
            c3 <- c.channel(3)
            sc <- s.channel(Protocol)
            s3 <- s.channel(3)
            obs <- observer()
            // the reply is written whole before the marker, and the reader routes in order: once
            // the marker is here, every SDU of the reply is queued
            _ <- sc.send(reply) *> sc.flush
            _ <- s3.send(raw(1))
            _ <- c3.recvPrefix(16)(b =>
              if b.size >= 1 then DecodeResult.Decoded((), 1) else DecodeResult.NeedMore
            )
            got <- cc.receive(1024, obs, IO.pure(scope))(batch)
          yield got
        }
      }
      hooks <- chunks.get
      sizes <- receipts.get
    yield
      assertEquals(result, Right(Batch(List(300, 301, 302, 303, 304, 305, 306, 307))))
      assertEquals(hooks, Vector(Hook.Await, Hook.Chunk))
      assertEquals(sizes, Vector(reply.size.toLong))

  // --- the observer's own transitions (Driver/Progress.hs 256-313) ---

  /** Two replies queued before the first is read, the responder's run ended after it, `later`
    * queued too, and the next run's receive under a new observer of `limit`: its result, how many
    * chunks its scope heard of, and its receipts.
    */
  private def restartedReceive(limit: Long, later: Option[Bytes]) =
    (Ref[IO].of(0), Ref[IO].of(0), Ref[IO].of(Vector.empty[(Long, Trailing)])).tupled.flatMap {
      (waits, chunks, receipts) =>
        val scope = quiet.copy(
          awaiting = waits.update(_ + 1),
          receivedChunk = chunks.update(_ + 1),
          complete = (receipt, left) => receipts.update(_ :+ (receipt.bytes, left))
        )
        typed {
          linked(Set(Protocol, 3), server = Mux.Config(role = Mux.Role.Responder)).use { (c, s) =>
            for
              cc <- c.channel(Protocol)
              mark <- c.channel(3)
              sc <- s.channel(Protocol)
              marked <- s.channel(3)
              // a byte of the other protocol, read, shows that what was sent before it is queued
              queue = (reply: Bytes) => cc.send(reply) *> cc.flush
              queued = mark.send(raw(0)) *> mark.flush *>
                marked.recvPrefix(1)(got =>
                  if got.size == 0 then DecodeResult.NeedMore else DecodeResult.Decoded((), 1)
                )
              _ <- queue(encodeReply(1)) *> queue(encodeReply(2)) *> queued
              first <- observer().flatMap(sc.receive(1024, _, IO.pure(quiet))(batch))
              _ <- s.finishResponder(Protocol)
              _ <- later.traverse_(queue(_) *> queued)
              second <- observer(limit).flatMap(obs =>
                typed(sc.receive(1024, obs, IO.pure(scope))(batch))
              )
            yield (first, second)
          }
        }.product((waits.get, chunks.get, receipts.get).tupled)
    }

  test("a responder's new run observes the bytes its last run left as one chunk"):
    restartedReceive(limit = 4096, later = None).map((result, heard) =>
      assertEquals(result, Right((Batch(List(1)), Right(Batch(List(2))))))
      assertEquals(heard, (1, 1, Vector((4L, Trailing.Empty))))
    )

  test("bytes that arrived before a responder's new run are part of its first chunk"):
    restartedReceive(limit = 4096, later = Some(encodeReply(3))).map((result, heard) =>
      assertEquals(result, Right((Batch(List(1)), Right(Batch(List(2))))))
      assertEquals(heard, (1, 1, Vector((4L, Trailing.Buffered))))
    )

  test("the chunk bound holds for the first chunk of a responder's new run"):
    restartedReceive(limit = 7, later = Some(encodeReply(3))).map((result, heard) =>
      assertEquals(
        result,
        Right(
          (
            Batch(List(1)),
            Left(
              NetworkError.IllegalTransition(
                Protocol,
                NetworkError.RuntimeViolation.ProgressInputLimit(8, 7)
              )
            )
          )
        )
      )
      assertEquals(heard, (1, 0, Vector.empty[(Long, Trailing)]))
    )

  test("a reply must end in the last chunk, and keeps its trailing input's read time"):
    val state = Progress.ObserverState(12, Some(Progress.ChunkObservation(5, 3.seconds)))
    assertEquals(
      state.complete(2),
      Right(
        (
          MessageReceipt(10, 3.seconds),
          Trailing.Buffered,
          Progress.ObserverState(2, Some(Progress.ChunkObservation(2, 3.seconds)))
        )
      )
    )
    assertEquals(
      state.complete(0),
      Right((MessageReceipt(12, 3.seconds), Trailing.Empty, Progress.ObserverState.empty))
    )
    assertEquals(state.complete(4).map(_._1), Right(MessageReceipt(8, 3.seconds)))
    assertEquals(state.complete(5), Left(NetworkError.RuntimeViolation.InvalidProgressTrailing))
    assertEquals(
      Progress.ObserverState.empty.complete(0),
      Left(NetworkError.RuntimeViolation.InvalidProgressTrailing)
    )
    assertEquals(
      state.chunk(4, 7.seconds),
      Progress.ObserverState(16, Some(Progress.ChunkObservation(4, 7.seconds)))
    )
    assertEquals(bound(4).admit(4), Right(4L))
    assertEquals(bound(4).admit(5), Left(NetworkError.RuntimeViolation.ProgressInputLimit(5, 4)))

  test("an oversized chunk reports its size capped at the largest SizeInBytes, as toSizeInBytes"):
    assertEquals(
      bound(1024).admit(0xffffffffL),
      Left(NetworkError.RuntimeViolation.ProgressInputLimit(0xffffffffL, 1024))
    )
    assertEquals(
      bound(1024).admit(0x100000000L),
      Left(NetworkError.RuntimeViolation.ProgressInputLimit(0xffffffffL, 1024))
    )

  // --- the receive's start, its failures and its end (Driver/Limits.hs 306-316,
  // Driver/Progress.hs 245-249 and 295-330 at b658ab88) ---

  test("a callback's typed error reaches the scope as that error"):
    val rejected = NetworkError.IngressLimit(Protocol, 99)
    for
      failed <- Ref[IO].of(Vector.empty[ReceiveFailure])
      result <- observer().flatMap { obs =>
        exchange(
          c =>
            // the scope raises through the receiving caller's own capability
            val scope = quiet.copy(
              receivedChunk = rejected.raise[IO, Unit],
              failed = cause => failed.update(_ :+ cause)
            )
            c.receive(1024, obs, IO.pure(scope))(batch)
          ,
          s => s.send(encodeReply(1))
        )
      }
      failures <- failed.get
    yield
      assertEquals(result, Left(rejected))
      assertEquals(failures, Vector(ReceiveFailure.Raised(rejected)))

  test("a decoder whose start throws fails the registered scope once, before any read"):
    val broken = new IllegalStateException("no initial cursor")
    val throwing = new IncrementalDecoder[Batch]:
      type Cursor = Unit
      def initial: Unit = throw broken
      def resume(cursor: Unit, input: Bytes): (Unit, DecodeResult[Batch]) =
        ((), DecodeResult.NeedMore)
    for
      hooks <- Ref[IO].of(Vector.empty[Hook])
      failures <- Ref[IO].of(Vector.empty[ReceiveFailure])
      note = (hook: Hook) => hooks.update(_ :+ hook)
      scope = ReceiveScope[IO](
        note(Hook.Await),
        note(Hook.Chunk),
        (_, _) => note(Hook.Complete),
        cause => failures.update(_ :+ cause)
      )
      result <- observer().flatMap { obs =>
        exchange(
          c =>
            c.receive(1024, obs, IO.pure(scope))(throwing)
              .attempt
              .flatMap(first =>
                // nothing was read: the reply is there for the next receive
                c.receive(1024, obs, IO.pure(quiet))(batch).map((first, _))
              ),
          s => s.send(encodeReply(1))
        )
      }
      called <- hooks.get
      failed <- failures.get
    yield
      assertEquals(result, Right((Left(broken), Batch(List(1)))))
      assertEquals(called, Vector.empty)
      assertEquals(failed, Vector(ReceiveFailure.Defect(broken)))

  test("a receive its completion ended tells a later cancellation to no scope"):
    for
      failures <- Ref[IO].of(Vector.empty[ReceiveFailure])
      committed <- Deferred[IO, Unit]
      obs <- observer()
      scope = quiet.copy(failed = cause => failures.update(_ :+ cause))
      next = Progress.ObserverState(3, Some(Progress.ChunkObservation(3, 1.second)))
      receive = typed(
        Progress.observed(obs, IO.pure(scope))(_ =>
          obs.commit(next) *> committed.complete(()) *> IO.never[Unit]
        )
      )
      fiber <- receive.start
      _ <- committed.get *> fiber.cancel
      failed <- failures.get
      after <- obs.get
    yield
      assertEquals(failed, Vector.empty)
      // the failure still ends the run's input, as recvFailed does after a completion
      assertEquals(after, Progress.ObserverState.empty)

  test("the handshake channel refuses an observed receive before acquiring a scope"):
    typed {
      Bearer.inMemory[IO]().flatMap { (ours, _) =>
        Mux.handshakeResource(ours, Set(Protocols.Handshake), Mux.Config()).use { mux =>
          for
            acquired <- Ref[IO].of(false)
            channel <- mux.channel(Protocols.Handshake)
            obs <- observer()
            result <- typed(
              channel.receive(1024, obs, acquired.set(true).as(quiet))(batch)
            )
            seen <- acquired.get
          yield (result, seen)
        }
      }
    }.map(result =>
      assertEquals(
        result,
        Right(
          (
            Left(
              NetworkError.IllegalTransition(
                Protocols.Handshake,
                NetworkError.RuntimeViolation.UnexpectedProtocol(Protocols.Handshake)
              )
            ),
            false
          )
        )
      )
    )

  test("a handshake channel of a mux without the handshake's input refuses an observed receive"):
    TestControl
      .executeEmbed(typed {
        linked(Set(Protocols.Handshake, Protocol)).use { (c, _) =>
          for
            acquired <- Ref[IO].of(false)
            channel <- c.channel(Protocols.Handshake)
            obs <- observer()
            result <- typed(channel.receive(1024, obs, acquired.set(true).as(quiet))(batch))
            seen <- acquired.get
          yield (result, seen)
        }
      })
      .map(result =>
        assertEquals(
          result,
          Right(
            (
              Left(
                NetworkError.IllegalTransition(
                  Protocols.Handshake,
                  NetworkError.RuntimeViolation.UnexpectedProtocol(Protocols.Handshake)
                )
              ),
              false
            )
          )
        )
      )

  test("an application channel of a connection that ran its handshake receives observed"):
    typed {
      Resource
        .eval(Bearer.inMemory[IO]())
        .flatMap { (ours, theirs) =>
          (
            Mux.handshakeResource(ours, Set(Protocols.Handshake, Protocol), Mux.Config()),
            Mux.handshakeResource(
              theirs,
              Set(Protocols.Handshake, Protocol),
              Mux.Config(role = Mux.Role.Responder)
            )
          ).tupled
        }
        .use { (client, server) =>
          for
            c <- client.channel(Protocols.Handshake)
            s <- server.channel(Protocols.Handshake)
            _ <- typed(serveHandshake(s, Handshake.defaultNodeToNode(42L))).start
            _ <- HandshakeClient.run(c, Handshake.defaultNodeToNode(42L))
            _ <- client.installApplication(Set(Protocol), Set.empty)
            _ <- server.installApplication(Set.empty, Set(Protocol))
            responder <- server.channel(Protocol, Mux.Role.Responder)
            initiator <- client.channel(Protocol)
            obs <- observer()
            _ <- responder.send(encodeReply(1))
            reply <- initiator.receive(1024, obs, IO.pure(quiet))(batch)
          yield reply
        }
    }.map(result => assertEquals(result, Right(Batch(List(1)))))

  test("the time limit does not count the reply's completion"):
    // on the virtual clock: the completion callback is held 30 ms, more than the limit
    for
      released <- Deferred[IO, Unit]
      control <- TestControl.execute(
        observer().flatMap { obs =>
          exchange(
            c =>
              c.recvObserved(
                limited(1024),
                obs,
                IO.pure(quiet.copy(complete = (_, _) => released.get)),
                ProtocolDeadline.After(20.millis),
                "busy"
              )(batch),
            s => s.send(encodeReply(1))
          )
        }
      )
      _ <- control.tick
      _ <- control.advanceAndTick(30.millis)
      held <- control.results
      _ <- released.complete(())
      _ <- control.tick
      ended <- control.results
    yield
      assertEquals(held, None)
      assertEquals(
        ended,
        Some(
          cats.effect.Outcome
            .Succeeded[cats.Id, Throwable, Either[NetworkError, Batch]](Right(Batch(List(1))))
        )
      )
