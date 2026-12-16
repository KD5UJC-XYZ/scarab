// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.network

import xyz.kd5ujc.scarab.protocol.ProtocolError
import cats.effect.{IO, Ref, Resource}
import cats.mtl.Handle
import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.{Bytes, DomainError}
import xyz.kd5ujc.scarab.protocol.{
  CardanoBlockFetch,
  ChainSync,
  Handshake,
  LocalTxMonitor,
  LocalTxSubmission
}
import xyz.kd5ujc.scarab.protocol.CardanoBlockFetch.RawNtNBlock
import xyz.kd5ujc.scarab.protocol.ChainSync.{Point, Role, UInt64}
import xyz.kd5ujc.scarab.protocol.LocalTxMonitor.{Kind, Message, State}
import xyz.kd5ujc.scarab.network.LocalTxMonitorServer.{Held, Snapshot, TxMeasure}
import fs2.concurrent.SignallingRef
import munit.CatsEffectSuite

/** The node-to-client LocalTxMonitor and local ChainSync servers against clients over an in-memory
  * bearer, with a toy mempool (a list of one-byte "transactions") and a toy chain.
  */
class LocalTxMonitorServerSuite extends FailsOnUncaught:
  private val magic = 42L
  private val capacity = TxMeasure(1000, 5000, 7000, 2048)

  private def txItem(n: Int): Bytes = Bytes(Vector(0x82, 0x06, 0x41, n & 255).map(_.toByte))
  private def idItem(n: Int): Bytes = Bytes(Vector(0x82, 0x06, 0x41, (n + 100) & 255).map(_.toByte))

  private def snapshot(slot: Int, txs: Vector[Int]): Snapshot =
    Snapshot(
      slot,
      txs.map(n => Held(txItem(n), TxMeasure(10 + n, n * 2, n * 3, n))),
      item => Right(txs.exists(n => idItem(n) == item)),
      capacity,
      (BigInt(slot), txs.map(_.toLong))
    )

  /** The toy mempool: its current snapshot, replaced by the test. */
  private final class Toy(val current: SignallingRef[IO, Snapshot]):
    val source: LocalTxMonitorServer.Source[IO] = new LocalTxMonitorServer.Source[IO]:
      def acquire = current.get
      def awaitChange(seen: Snapshot): IO[Snapshot] =
        current.discrete.find(_.identity != seen.identity).compile.lastOrError
      def txIds = LocalTxMonitor.TxIdReader.whole

  private def toy(slot: Int, txs: Int*): IO[Toy] =
    SignallingRef[IO, Snapshot](snapshot(slot, txs.toVector)).map(new Toy(_))

  /** A toy chain of blocks 1 to `n` whose bytes are `size` long. */
  private def chainSource(
      n: Int,
      size: Int
  ): Resource[IO, ChainSyncServer.Source[IO, RawNtNBlock]] =
    def block(i: Int): RawNtNBlock =
      RawNtNBlock.from(Bytes(Vector.fill(size)(i.toByte))).toOption.get
    def point(i: Int): Point = Point.Block(UInt64.saturating(i), Bytes(Vector.fill(32)(i.toByte)))
    def tip(i: Int) = ChainSync.Tip(point(i), UInt64.saturating(i))
    Resource.eval(Ref.of[IO, Int](0)).map { cursor =>
      new ChainSyncServer.Source[IO, RawNtNBlock]:
        def intersect(points: Vector[Point]) =
          points.find(p => p == Point.Origin || (1 to n).exists(point(_) == p)) match
            case Some(Point.Origin) => cursor.set(0).as(Right(Point.Origin -> tip(n)))
            case Some(p) =>
              val i = (1 to n).find(point(_) == p).get
              cursor.set(i).as(Right(p -> tip(n)))
            case None => IO.pure(Left(tip(n)))
        def poll =
          cursor.modify(c =>
            if c < n then
              (
                c + 1,
                Some(ChainSyncServer.Update.RollForward(point(c + 1), block(c + 1), tip(n)))
              )
            else (c, None)
          )
        def await = IO.never
    }

  private def sendTo[A](
      ch: MuxChannel[IO],
      encoded: Either[ProtocolError, Bytes]
  )(using Handle[IO, NetworkError]): IO[Unit] =
    IO.fromEither(encoded.left.map(e => RuntimeException(e.toString))).flatMap(ch.send)

  private def monitorSend(ch: MuxChannel[IO], state: State, m: Message)(using
      Handle[IO, NetworkError]
  ): IO[Unit] =
    sendTo(ch, LocalTxMonitor.encode(state, Role.Client, m))

  private def monitorReceive(ch: MuxChannel[IO], state: State)(using Handle[IO, NetworkError]) =
    ch.recvPrefix(LocalTxMonitor.MaxMessageBytes)(
      LocalTxMonitor.decodePrefix(state, Role.Server, _)
    )

  private def connected[A](
      monitor: Option[LocalTxMonitorServer.Source[IO]],
      chain: Option[Resource[IO, ChainSyncServer.Source[IO, RawNtNBlock]]]
  )(
      body: (MuxChannel[IO], MuxChannel[IO]) => Handle[IO, NetworkError] ?=> IO[A]
  ): IO[(A, String)] =
    Resource.eval(Bearer.inMemory[IO]()).use { (clientEnd, serverEnd) =>
      Handle
        .allow[NetworkError](
          NodeToClientServer
            .accept(
              serverEnd,
              magic,
              _ => IO.pure(LocalTxSubmissionServer.Response.Accepted),
              LocalTxSubmission.TxReader.whole,
              None,
              chainSync = chain,
              txMonitor = monitor
            )
            .map(_.message)
        )
        .rescue(e => IO.pure(e.message))
        .background
        .use { _ =>
          Handle
            .allow[NetworkError] {
              Mux.resource(clientEnd, Set(0, 5, 6, 9), Mux.Config()).use { mux =>
                for
                  hs <- mux.channel(0)
                  _ <- HandshakeClient.run(
                    hs,
                    Vector(16, 23).map(v => v -> Handshake.Data(magic)),
                    suite = Handshake.Suite.NodeToClient
                  )
                  monitorChannel <- mux.channel(9)
                  chainChannel <- mux.channel(5)
                  submission <- mux.channel(6)
                  out <- body(monitorChannel, chainChannel)
                  _ <- sendTo(
                    submission,
                    LocalTxSubmission.encode(
                      LocalTxSubmission.State.Idle,
                      Role.Client,
                      LocalTxSubmission.Message.Done
                    )
                  )
                  _ <- submission.flush
                yield out
              }
            }
            .rescue(e => IO.raiseError[A](RuntimeException(e.message)))
            .map(out => out -> "client finished")
        }
    }

  test("GetSizes saturates a capacity or a size above a Word32; the measures are exact") {
    def snapshot(capacity: Long, sizes: Vector[Long]): Snapshot =
      val held = sizes.zipWithIndex.map((b, i) => Held(txItem(i), TxMeasure(b, 0, 0, 0)))
      Snapshot(
        0,
        held,
        _ => Right(false),
        TxMeasure(capacity, 0, 0, capacity),
        (BigInt(0), Vector.empty)
      )
    // at 2^32 - 1, as it is
    assertEquals(
      snapshot(4294967295L, Vector(4294967295L)).sizes,
      LocalTxMonitor.Sizes(4294967295L, 4294967295L, 1)
    )
    // above it, 2^32 - 1, and the reply encodes (a `Word32` field,
    // `LocalTxMonitor/Codec.hs:95-101`, ouroboros-network c45735a5)
    val over = snapshot(1L << 32, Vector.fill(3)(1L << 31))
    assertEquals(over.sizes, LocalTxMonitor.Sizes(4294967295L, 4294967295L, 3))
    assert(
      LocalTxMonitor
        .encode(State.Busy(Kind.GetSizes), Role.Server, Message.ReplyGetSizes(over.sizes))
        .isRight
    )
    // a measure is an integer of any size on the wire, so it is sent as it is
    val measures = LocalTxMonitorServer.measures(over.txs, over.capacity)
    assertEquals(
      measures.byName("transaction_bytes"),
      LocalTxMonitor.Measure(BigInt(3L << 31), BigInt(1L << 32))
    )
    assertEquals(
      measures.byName("reference_scripts_bytes"),
      LocalTxMonitor.Measure(0, BigInt(1L << 32))
    )
    assert(
      LocalTxMonitor
        .encode(State.Busy(Kind.GetMeasures), Role.Server, Message.ReplyGetMeasures(measures))
        .isRight
    )
  }

  test("acquire, walk the transactions, ask for a member, the sizes and the measures") {
    toy(7, 1, 2, 3).flatMap { t =>
      connected(Some(t.source), None) { (ch, _) =>
        for
          _ <- monitorSend(ch, State.Idle, Message.Acquire)
          acquired <- monitorReceive(ch, State.Acquiring)
          _ <- monitorSend(ch, State.Acquired, Message.GetSizes)
          sizes <- monitorReceive(ch, State.Busy(Kind.GetSizes))
          _ <- monitorSend(ch, State.Acquired, Message.NextTx)
          first <- monitorReceive(ch, State.Busy(Kind.NextTx))
          _ <- monitorSend(ch, State.Acquired, Message.GetMeasures)
          measures <- monitorReceive(ch, State.Busy(Kind.GetMeasures))
          _ <- monitorSend(ch, State.Acquired, Message.GetSizes)
          sizesAfter <- monitorReceive(ch, State.Busy(Kind.GetSizes))
          _ <- monitorSend(ch, State.Acquired, Message.NextTx)
          second <- monitorReceive(ch, State.Busy(Kind.NextTx))
          _ <- monitorSend(ch, State.Acquired, Message.NextTx)
          third <- monitorReceive(ch, State.Busy(Kind.NextTx))
          _ <- monitorSend(ch, State.Acquired, Message.NextTx)
          end <- monitorReceive(ch, State.Busy(Kind.NextTx))
          _ <- monitorSend(ch, State.Acquired, Message.HasTx(idItem(2)))
          has <- monitorReceive(ch, State.Busy(Kind.HasTx))
          _ <- monitorSend(ch, State.Acquired, Message.HasTx(idItem(9)))
          hasNot <- monitorReceive(ch, State.Busy(Kind.HasTx))
          _ <- monitorSend(ch, State.Acquired, Message.Release)
          _ <- monitorSend(ch, State.Idle, Message.Done)
        yield (acquired, sizes, first, measures, sizesAfter, second, third, end, has, hasNot)
      }.map {
        case ((acquired, sizes, first, measures, sizesAfter, second, third, end, has, hasNot), _) =>
          assertEquals(acquired, Message.Acquired(7))
          // the sizes describe the whole snapshot, before and after NextTx
          val expected = LocalTxMonitor.Sizes(1000, 11 + 12 + 13, 3)
          assertEquals(sizes, Message.ReplyGetSizes(expected))
          assertEquals(sizesAfter, Message.ReplyGetSizes(expected))
          assertEquals(first, Message.ReplyNextTx(Some(txItem(1))))
          assertEquals(second, Message.ReplyNextTx(Some(txItem(2))))
          assertEquals(third, Message.ReplyNextTx(Some(txItem(3))))
          assertEquals(end, Message.ReplyNextTx(None))
          // the measures cover what NextTx has not handed out: transactions 2 and 3
          measures match
            case Message.ReplyGetMeasures(m) =>
              assertEquals(m.txCount, 2L)
              assertEquals(m.byName.keys.toList, LocalTxMonitorServer.MeasureNames)
              assertEquals(m.byName("transaction_bytes"), LocalTxMonitor.Measure(12 + 13, 1000))
              assertEquals(m.byName("ex_units_memory"), LocalTxMonitor.Measure(4 + 6, 5000))
              assertEquals(m.byName("ex_units_steps"), LocalTxMonitor.Measure(6 + 9, 7000))
              assertEquals(m.byName("reference_scripts_bytes"), LocalTxMonitor.Measure(5, 2048))
            case other => fail(other.toString)
          assertEquals(has, Message.ReplyHasTx(true))
          assertEquals(hasNot, Message.ReplyHasTx(false))
      }
    }
  }

  test(
    "the acquired snapshot does not change while the pool does; AwaitAcquire waits for a change"
  ) {
    Settled { settle =>
      toy(7, 1).flatMap { t =>
        connected(Some(t.source), None) { (ch, _) =>
          for
            _ <- monitorSend(ch, State.Idle, Message.Acquire)
            a1 <- monitorReceive(ch, State.Acquiring)
            _ <- t.current.set(snapshot(8, Vector(1, 2)))
            _ <- monitorSend(ch, State.Acquired, Message.NextTx)
            held <- monitorReceive(ch, State.Busy(Kind.NextTx))
            _ <- monitorSend(ch, State.Acquired, Message.NextTx)
            none <- monitorReceive(ch, State.Busy(Kind.NextTx))
            // the pool already differs: AwaitAcquire answers with the new snapshot
            _ <- monitorSend(ch, State.Acquired, Message.AwaitAcquire)
            a2 <- monitorReceive(ch, State.Acquiring)
            // the pool equals the snapshot just acquired: AwaitAcquire waits
            _ <- monitorSend(ch, State.Acquired, Message.AwaitAcquire)
            waiting <- Peers.typed(monitorReceive(ch, State.Acquiring)).start
            // the waiter is still blocked once every fiber has done all it can
            completedEarly <- IO.race(waiting.join, settle).map(_.isLeft)
            _ <- t.current.set(snapshot(9, Vector(1, 2)))
            a3 <- waiting.joinWithNever.flatMap(Fibers.land(_))
            _ <- monitorSend(ch, State.Acquired, Message.GetSizes)
            sizes <- monitorReceive(ch, State.Busy(Kind.GetSizes))
            _ <- monitorSend(ch, State.Acquired, Message.Release)
            // after Release the client acquires afresh
            _ <- monitorSend(ch, State.Idle, Message.Acquire)
            a4 <- monitorReceive(ch, State.Acquiring)
            _ <- monitorSend(ch, State.Acquired, Message.Release)
            _ <- monitorSend(ch, State.Idle, Message.Done)
          yield (a1, held, none, a2, completedEarly, a3, sizes, a4)
        }.map { case ((a1, held, none, a2, completedEarly, a3, sizes, a4), _) =>
          assertEquals(a1, Message.Acquired(7))
          assertEquals(held, Message.ReplyNextTx(Some(txItem(1))))
          assertEquals(none, Message.ReplyNextTx(None))
          assertEquals(a2, Message.Acquired(8))
          assertEquals(completedEarly, false)
          assertEquals(a3, Message.Acquired(9))
          assertEquals(sizes, Message.ReplyGetSizes(LocalTxMonitor.Sizes(1000, 11 + 12, 2)))
          assertEquals(a4, Message.Acquired(9))
        }
      }
    }
  }

  test("a client message in the wrong state ends the connection with a protocol error") {
    toy(7).flatMap { t =>
      Resource.eval(Bearer.inMemory[IO]()).use { (clientEnd, serverEnd) =>
        Handle
          .allow[NetworkError](
            NodeToClientServer
              .accept(
                serverEnd,
                magic,
                _ => IO.pure(LocalTxSubmissionServer.Response.Accepted),
                LocalTxSubmission.TxReader.whole,
                txMonitor = Some(t.source)
              )
              .map(_.message)
          )
          .rescue(e => IO.pure(e.message))
          .start
          .flatMap { server =>
            Handle
              .allow[NetworkError] {
                Mux.resource(clientEnd, Set(0, 9), Mux.Config()).use { mux =>
                  for
                    hs <- mux.channel(0)
                    _ <- HandshakeClient.run(
                      hs,
                      Vector(16).map(v => v -> Handshake.Data(magic)),
                      suite = Handshake.Suite.NodeToClient
                    )
                    ch <- mux.channel(9)
                    // NextTx before Acquire: the bytes [5] are not a message of Idle
                    _ <- ch.send(Bytes(Vector(0x81, 0x05).map(_.toByte)))
                    _ <- ch.flush
                    reason <- server.joinWithNever
                  yield reason
                }
              }
              .rescue(e => IO.raiseError[String](RuntimeException(e.message)))
          }
          .map(reason => assert(reason.contains("local-tx-monitor"), reason))
      }
    }
  }

  /** A server whose snapshot refuses an id, its muxes opened by `openMux`: whether the client was
    * acquired, and how the server's connection ended.
    */
  private def refusedId(
      openMux: NodeToClientServer.MuxFactory[IO]
  ): IO[(Message, Either[NetworkError, LocalTxSubmissionServer.End])] = {
    val refusing = snapshot(7, Vector(1)).copy(has = _ => Left(refusal))
    val source = new LocalTxMonitorServer.Source[IO]:
      def acquire = IO.pure(refusing)
      def awaitChange(seen: Snapshot) = IO.never
      def txIds = LocalTxMonitor.TxIdReader.whole
    // the server runs in a fiber of the connection's scope, cancelled when it closes
    val connection = Resource.eval(Bearer.inMemory[IO]()).flatMap { (clientEnd, serverEnd) =>
      Handle
        .allow[NetworkError](
          NodeToClientServer
            .acceptBackend[IO, Nothing](
              serverEnd,
              magic,
              _ => IO.pure(LocalTxSubmissionServer.Response.Accepted),
              LocalTxSubmission.TxReader.whole,
              stateQuery = None,
              txMonitor = Some(source),
              openMux = openMux
            )
            .map(end =>
              Right(end.fold(identity, identity)): Either[NetworkError, LocalTxSubmissionServer.End]
            )
        )
        .rescue(e => IO.pure(Left(e)))
        .background
        .map(joined => (clientEnd, joined.flatMap(_.embedNever)))
    }
    // a reply to the refused id, or none once the client sees the connection end
    def reply(ch: MuxChannel[IO]): IO[Option[Message]] =
      Handle
        .allow[NetworkError](monitorReceive(ch, State.Busy(Kind.HasTx)).map(Option(_)))
        .rescue(_ => IO.pure(None))
    connection.use { (clientEnd, server) =>
      Handle
        .allow[NetworkError] {
          Mux.resource(clientEnd, Set(0, 9), Mux.Config()).use { mux =>
            for
              hs <- mux.channel(0)
              _ <- HandshakeClient.run(
                hs,
                Vector(23).map(v => v -> Handshake.Data(magic)),
                suite = Handshake.Suite.NodeToClient
              )
              ch <- mux.channel(9)
              _ <- monitorSend(ch, State.Idle, Message.Acquire)
              acquired <- monitorReceive(ch, State.Acquiring)
              _ <- monitorSend(ch, State.Acquired, Message.HasTx(idItem(1)))
              _ <- ch.flush
              first <- IO.race(server, reply(ch))
              ended <- first match
                case Left(ended)         => IO.pure(ended)
                case Right(None)         => server
                case Right(Some(answer)) => IO(fail(s"a refused id was answered: $answer"))
            yield (acquired, ended)
          }
        }
        .rescue(e => IO.raiseError(RuntimeException(e.message)))
    }
  }

  private val refusal =
    ProtocolError.UndecodableTxId(LocalTxMonitorServerSuite.ToyRefusal.NotAnId)

  test("an id the snapshot refuses ends the connection with the protocol's decode error") {
    refusedId(NodeToClientServer.MuxFactory.nodeToClient[IO]).map { (acquired, ended) =>
      assertEquals(acquired, Message.Acquired(7))
      assertEquals(ended, Left(NetworkError.Decode(Protocols.LocalTxMonitor, refusal)))
    }
  }

  test("under counters, that end counts as LocalTxMonitor's responder failing, once") {
    MuxCounters.make[IO].flatMap { counters =>
      refusedId(NodeToClientServer.MuxFactory.counted[IO](counters)).flatMap { (_, ended) =>
        counters.failures.map { counted =>
          assertEquals(ended, Left(NetworkError.Decode(Protocols.LocalTxMonitor, refusal)))
          assertEquals(
            counted,
            MuxCounters.Failures.none.counted(
              MuxCounters.Failure.MiniProtocol(Protocols.LocalTxMonitor, Mux.Role.Responder)
            )
          )
        }
      }
    }
  }

  test("local ChainSync serves whole blocks larger than the node-to-node message bound") {
    val size = 150000
    connected(None, Some(chainSource(3, size))) { (_, ch) =>
      val codec = CardanoBlockFetch.payloadCodec()
      val limits = ChainSync.Limits.NodeToClient
      def send(state: ChainSync.State, m: ChainSync.Message[RawNtNBlock]): IO[Unit] =
        sendTo(ch, ChainSync.encode(state, Role.Client, m, codec, limits))
      def receive(state: ChainSync.State) =
        ch.recvPrefix(limits.maxMessageBytes)(
          ChainSync.decodePrefix(state, Role.Server, _, codec, limits)
        )
      for
        _ <- send(ChainSync.State.Idle, ChainSync.Message.FindIntersect(Vector(Point.Origin)))
        found <- receive(ChainSync.State.Intersect)
        _ <- send(ChainSync.State.Idle, ChainSync.Message.RequestNext)
        one <- receive(ChainSync.State.NextCanAwait)
        _ <- send(ChainSync.State.Idle, ChainSync.Message.RequestNext)
        two <- receive(ChainSync.State.NextCanAwait)
        _ <- send(ChainSync.State.Idle, ChainSync.Message.RequestNext)
        three <- receive(ChainSync.State.NextCanAwait)
        _ <- send(ChainSync.State.Idle, ChainSync.Message.Done)
      yield (found, List(one, two, three))
    }.map { case ((found, blocks), _) =>
      found match
        case ChainSync.Message.IntersectFound(Point.Origin, _) => ()
        case other                                             => fail(other.toString)
      assertEquals(
        blocks.collect { case ChainSync.Message.RollForward(b, _) =>
          b.bytes.size -> b.bytes.value.head
        },
        List(size -> 1.toByte, size -> 2.toByte, size -> 3.toByte)
      )
    }
  }

  test(
    "LocalTxMonitorServer serves NextTx, HasTx, GetSizes, GetMeasures, AwaitAcquire across Shelley..Dijkstra"
  ):
    import xyz.kd5ujc.scarab.protocol.Era
    val shelleyBased = Vector(
      Era.Shelley,
      Era.Allegra,
      Era.Mary,
      Era.Alonzo,
      Era.Babbage,
      Era.Conway,
      Era.Dijkstra
    )
    def eraTxItem(era: Era, n: Int): Bytes =
      Bytes(Vector(0x82, era.index, 0xd8, 0x18, 0x41, n & 255).map(_.toByte))
    def eraIdItem(era: Era, n: Int): Bytes =
      Bytes(Vector(0x82, era.index, 0x58, 0x20).map(_.toByte) ++ Vector.fill(32)(n.toByte))
    def eraSnap(slot: Int, items: Vector[(Era, Int)]): Snapshot =
      val held = items.map((e, n) => Held(eraTxItem(e, n), TxMeasure(20 + n, n * 10, n * 20, n)))
      Snapshot(
        slot,
        held,
        item =>
          Right(
            items.exists((_, n) => shelleyBased.exists(e => eraIdItem(e, n) == item))
          ),
        capacity,
        (BigInt(slot), items.map((_, n) => n.toLong))
      )
    val initial = shelleyBased.zipWithIndex.map((e, i) => e -> (i + 1))
    val next = Vector(Era.Dijkstra -> 1, Era.Dijkstra -> 99)
    for
      current <- SignallingRef[IO, Snapshot](eraSnap(100, initial))
      source = new LocalTxMonitorServer.Source[IO]:
        def acquire = current.get
        def awaitChange(seen: Snapshot) =
          current.discrete.find(_.identity != seen.identity).compile.lastOrError
        def txIds = LocalTxMonitor.TxIdReader.whole
      out <- connected(Some(source), None) { (ch, _) =>
        for
          _ <- monitorSend(ch, State.Idle, Message.Acquire)
          a1 <- monitorReceive(ch, State.Acquiring)
          _ <- monitorSend(ch, State.Acquired, Message.GetSizes)
          sizes1 <- monitorReceive(ch, State.Busy(Kind.GetSizes))
          nextReplies <- shelleyBased.traverse(_ =>
            monitorSend(ch, State.Acquired, Message.NextTx) *>
              monitorReceive(ch, State.Busy(Kind.NextTx))
          )
          _ <- monitorSend(ch, State.Acquired, Message.NextTx)
          end1 <- monitorReceive(ch, State.Busy(Kind.NextTx))
          _ <- monitorSend(ch, State.Acquired, Message.GetMeasures)
          measuresAfterAll <- monitorReceive(ch, State.Busy(Kind.GetMeasures))
          hasCrossEra <- shelleyBased.traverse { queryEra =>
            monitorSend(ch, State.Acquired, Message.HasTx(eraIdItem(queryEra, 1))) *>
              monitorReceive(ch, State.Busy(Kind.HasTx))
          }
          _ <- current.set(eraSnap(101, next))
          _ <- monitorSend(ch, State.Acquired, Message.AwaitAcquire)
          a2 <- monitorReceive(ch, State.Acquiring)
          _ <- monitorSend(ch, State.Acquired, Message.GetMeasures)
          measures2 <- monitorReceive(ch, State.Busy(Kind.GetMeasures))
          _ <- monitorSend(ch, State.Acquired, Message.NextTx)
          dijkstra1 <- monitorReceive(ch, State.Busy(Kind.NextTx))
          _ <- monitorSend(ch, State.Acquired, Message.Release)
          _ <- monitorSend(ch, State.Idle, Message.Done)
        yield (
          a1,
          sizes1,
          nextReplies,
          end1,
          measuresAfterAll,
          hasCrossEra,
          a2,
          measures2,
          dijkstra1
        )
      }
    yield
      val (
        (a1, sizes1, nextReplies, end1, measuresAfterAll, hasCrossEra, a2, measures2, dijkstra1),
        _
      ) =
        out
      assertEquals(a1, Message.Acquired(100))
      assertEquals(
        sizes1,
        Message.ReplyGetSizes(LocalTxMonitor.Sizes(1000, initial.map((_, n) => 20L + n).sum, 7))
      )
      assertEquals(
        nextReplies,
        initial.map((e, n) => Message.ReplyNextTx(Some(eraTxItem(e, n))))
      )
      assertEquals(end1, Message.ReplyNextTx(None))
      measuresAfterAll match
        case Message.ReplyGetMeasures(m) => assertEquals(m.txCount, 0L)
        case other                       => fail(s"unexpected $other")
      assertEquals(hasCrossEra, Vector.fill(shelleyBased.size)(Message.ReplyHasTx(true)))
      assertEquals(a2, Message.Acquired(101))
      measures2 match
        case Message.ReplyGetMeasures(m) =>
          assertEquals(m.txCount, 2L)
          assertEquals(m.byName("transaction_bytes").size, BigInt(21 + 119))
        case other => fail(s"unexpected $other")
      assertEquals(dijkstra1, Message.ReplyNextTx(Some(eraTxItem(Era.Dijkstra, 1))))

object LocalTxMonitorServerSuite:
  /** A refusal of a toy id decoder. */
  enum ToyRefusal extends DomainError:
    case NotAnId
