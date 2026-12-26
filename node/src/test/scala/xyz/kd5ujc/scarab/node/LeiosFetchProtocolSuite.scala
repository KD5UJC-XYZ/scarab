// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.data.{NonEmptyMap, NonEmptySet, NonEmptyVector}
import cats.effect.{Deferred, IO, Ref, Resource}
import cats.effect.std.Queue
import cats.mtl.Raise
import cats.syntax.all.*
import fs2.io.file.{Files, Path}
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.leios.{BytesSize, JobCommitment, LeiosJob}
import xyz.kd5ujc.scarab.network.{
  FailsOnUncaught,
  Fibers,
  IngressLimits,
  LeiosFetchJob,
  LeiosFetchJobActions,
  LeiosFetchPipelined,
  LeiosFetchRequestHandler,
  LeiosFetchServer,
  LeiosNotifyPipelined,
  MuxChannel,
  NetworkError,
  Peers,
  Protocols
}
import xyz.kd5ujc.scarab.node.leiosfetch.FetchClient
import xyz.kd5ujc.scarab.protocol.{
  EbHash,
  EbPoint,
  LeiosFetch,
  LeiosFetchRefusal,
  LeiosNotify,
  LeiosTxHash,
  TxBitmaps
}
import xyz.kd5ujc.scarab.protocol.LeiosWord.{Word16, Word64}
import xyz.kd5ujc.scarab.storage.{LeiosEb, LeiosStoreLocks, LeiosStoreSuite, RocksLeiosStore}

import Peers.*

/** The LeiosFetch client against the server over an in-memory multiplexer, the server answering
  * from a real store, as the reference's `leiosFetchClientPeerPipelined` and `leiosFetchServerPeer`
  * run with `leiosFetchHandler` (ouroboros-consensus 2416493b `LeiosDemoOnlyTestFetch.hs` 545-683,
  * `LeiosDemoLogic.hs` 246-307): a body and its whole closure, more requests than the pipeline's
  * depth in their order, the server's refusals of what it does not hold, and the decision's
  * requests as the wire's.
  */
class LeiosFetchProtocolSuite extends FailsOnUncaught:
  import LeiosStoreSuite.{ok, allowing, word32, slot}

  private val dirs = ResourceFunFixture(Files.forAsync[IO].tempDirectory)

  private def tx(i: Int): Bytes = LeiosStoreSuite.tx(i)
  private def body(n: Int, transaction: Int => Bytes = tx): LeiosEb =
    LeiosStoreSuite.eb(
      NonEmptyVector.fromVectorUnsafe(
        Vector.tabulate(n)(i =>
          LeiosEb.hashTx(transaction(i)) -> word32(transaction(i).size.toLong)
        )
      )
    )

  /** A store holding `bodies` whole: each body, every transaction of its closure, transaction `i`
    * of each body being `transaction(i)`.
    */
  private def filled(
      dir: Path,
      bodies: Vector[(EbPoint, LeiosEb)],
      transaction: Int => Bytes = tx
  ): Resource[IO, RocksLeiosStore[IO]] =
    LeiosStoreLocks
      .resource[IO]
      .flatMap(locks => allowing(RocksLeiosStore.resource[IO](dir, locks)))
      .evalTap { s =>
        ok(bodies.traverse_ { (p, eb) =>
          LeiosFetchRig.write(s, p, eb, Vector.tabulate(eb.size)(i => i -> transaction(i)))
        })
      }

  /** A client and a server joined by an in-memory multiplexer, the server answering from `store`:
    * the client's result, and the server's failure, which ends the connection.
    */
  private def connected[A](store: RocksLeiosStore[IO])(
      client: Net ?=> MuxChannel[IO] => IO[A]
  ): IO[(Either[NetworkError, A], Option[NetworkError])] =
    connectedTo(LeiosFetchStoreHandler(store))(client)

  /** [[connected]], the server answering with `handler`. */
  private def connectedTo[A](handler: LeiosFetchRequestHandler[IO])(
      client: Net ?=> MuxChannel[IO] => IO[A]
  ): IO[(Either[NetworkError, A], Option[NetworkError])] =
    Deferred[IO, Option[NetworkError]].flatMap { served =>
      typed(
        linked(protocols = Set(Protocols.LeiosFetch)).use { (c, s) =>
          for
            cc <- c.channel(Protocols.LeiosFetch)
            sc <- s.channel(Protocols.LeiosFetch)
            server = Fibers
              .scoped[IO, NetworkError, Unit](NetworkError.Defect(_))(
                LeiosFetchServer.run(sc, handler)
              )
              // the connection ends with the server's failure: the test ends the client's side with
              // it at once, rather than at the client's 60-second limit for an answer
              .flatMap(r =>
                served
                  .complete(r.left.toOption) *> r.fold(e => s.abort(e) *> c.abort(e), _ => IO.unit)
              )
            result <- server.background.surround(client(cc))
          yield result
        }
      ).flatMap(r => served.tryGet.map(r -> _.flatten))
    }

  private val unhooked = LeiosFetchJobActions.none[IO]

  /** The client run over `jobs` in turn, then stopped once the last answer has been handled: the
    * stop is queued by its handler. A stop given while answers are outstanding would leave them
    * unhandled, as the reference's drain does.
    */
  private def fetch(channel: MuxChannel[IO], jobs: NonEmptyVector[LeiosFetchJob[IO]])(using
      Net
  ): IO[Unit] =
    Queue.unbounded[IO, LeiosFetchPipelined.Instruction[IO, Unit]].flatMap { q =>
      val stopping = jobs.last match
        case LeiosFetchJob.Block(p, actions, onReply) =>
          LeiosFetchJob.Block[IO](p, actions, eb => onReply(eb) *> q.offer(Left(())))
        case LeiosFetchJob.BlockTxs(p, bits, actions, onReply) =>
          LeiosFetchJob.BlockTxs[IO](p, bits, actions, txs => onReply(txs) *> q.offer(Left(())))
      (jobs.init :+ stopping).traverse_(job => q.offer(Right(job))) *>
        LeiosFetchRig.unobserved(channel, q.take)
    }

  private def bitmaps(offsets: Int*): TxBitmaps =
    TxBitmaps(
      offsets
        .groupBy(_ / 64)
        .toVector
        .sortBy(_._1)
        .map((w, offs) =>
          (
            Word16.from(BigInt(w)).fold(e => fail(e.toString), identity),
            Word64
              .from(offs.foldLeft(BigInt(0))((m, o) => m.setBit(63 - o % 64)))
              .fold(e => fail(e.toString), identity)
          )
        )
    )

  dirs.test("a body and its whole closure are fetched from a server that holds them") { dir =>
    val eb = body(70)
    val p = EbPoint(slot(10), EbHash.fromBytes(LeiosEb.hashTx(eb.encoded).bytes))
    filled(dir / "leios", Vector(p -> eb)).use { store =>
      for
        got <- Ref.of[IO, Vector[Vector[Bytes]]](Vector.empty)
        listed <- Ref.of[IO, Vector[Bytes]](Vector.empty)
        result <- connected(store)(ch =>
          fetch(
            ch,
            NonEmptyVector.of(
              LeiosFetchJob.Block[IO](p, unhooked, bytes => listed.update(_ :+ bytes)),
              LeiosFetchJob
                .BlockTxs[IO](p, bitmaps((0 until 70)*), unhooked, txs => got.update(_ :+ txs)),
              LeiosFetchJob
                .BlockTxs[IO](p, bitmaps(1, 63, 64, 69), unhooked, txs => got.update(_ :+ txs))
            )
          )
        )
        bodies <- listed.get
        answers <- got.get
      yield
        assertEquals(result, (Right(()), None))
        assertEquals(bodies, Vector(eb.encoded))
        assertEquals(answers, Vector(Vector.tabulate(70)(tx), Vector(1, 63, 64, 69).map(tx)))
    }
  }

  dirs.test("more requests than the pipeline's depth are answered, each in the order sent") { dir =>
    val eb = body(3)
    val p = EbPoint(slot(1), EbHash.fromBytes(Bytes(Vector.fill(32)(9))))
    val n = LeiosFetchPipelined.PipelineDepth * 2 + 7
    filled(dir / "leios", Vector(p -> eb)).use { store =>
      for
        order <- Ref.of[IO, Vector[Int]](Vector.empty)
        result <- connected(store)(ch =>
          fetch(
            ch,
            NonEmptyVector.fromVectorUnsafe(
              Vector.tabulate(n)(i =>
                LeiosFetchJob.BlockTxs[IO](
                  p,
                  bitmaps(i % 3),
                  unhooked,
                  txs => order.update(_ :+ i) *> IO(assertEquals(txs, Vector(tx(i % 3))))
                )
              )
            )
          )
        )
        seen <- order.get
      yield
        assertEquals(result, (Right(()), None))
        assertEquals(seen, Vector.range(0, n))
    }
  }

  dirs.test("the server refuses, and ends the connection over, what it does not hold") { dir =>
    val eb = body(3)
    val held = EbPoint(slot(1), EbHash.fromBytes(Bytes(Vector.fill(32)(9))))
    val unknown = EbPoint(slot(1), EbHash.fromBytes(Bytes(Vector.fill(32)(8))))
    val partial = EbPoint(slot(2), EbHash.fromBytes(Bytes(Vector.fill(32)(7))))
    filled(dir / "leios", Vector(held -> eb))
      .evalTap(s => ok(LeiosFetchRig.write(s, partial, eb, Vector(0 -> tx(0)))))
      .use { store =>
        def refusal(job: LeiosFetchJob[IO]) =
          connected(store)(ch => fetch(ch, NonEmptyVector.one(job))).map {
            case (Left(_), Some(NetworkError.LeiosFetchRefused(r))) => Some(r)
            case _                                                  => None
          }
        for
          block <- refusal(LeiosFetchJob.Block[IO](unknown, unhooked, _ => IO.unit))
          beyond <- refusal(LeiosFetchJob.BlockTxs[IO](held, bitmaps(0, 3), unhooked, _ => IO.unit))
          unwritten <- refusal(
            LeiosFetchJob.BlockTxs[IO](partial, bitmaps(0, 1), unhooked, _ => IO.unit)
          )
        yield
          assertEquals(block, Some(LeiosFetchRefusal.UnknownBlockRequested(unknown)))
          assertEquals(beyond, Some(LeiosFetchRefusal.UnknownTxsRequested(held, Vector(3))))
          assertEquals(unwritten, Some(LeiosFetchRefusal.UnknownTxsRequested(partial, Vector(1))))
      }
  }

  dirs.test(
    "an answer of transactions up to the request bound is sent whole, and one beyond refused"
  ) { dir =>
    // transactions of 16,000 bytes: 31 are 496,000 bytes, within the 500,000 a request may name
    // (#1968); 200 are 3.2 MB
    def large(i: Int): Bytes = Bytes(Vector.tabulate(16000)(j => ((i + j) % 251 + 1).toByte))
    val n = 200
    val eb = body(n, large)
    val p = EbPoint(slot(4), EbHash.fromBytes(Bytes(Vector.fill(32)(6))))
    def encoded(message: LeiosFetch.Message): Bytes =
      LeiosFetch.encode(message).fold(e => fail(e.toString), identity)
    val within = bitmaps((0 until 31)*)
    val all = bitmaps((0 until n)*)
    filled(dir / "leios", Vector(p -> eb), large).use { store =>
      for
        // the pipelined client, which keeps the limit of BlockTxs, 550,000 bytes
        received <- Ref[IO].of(Vector.empty[Bytes])
        pipelined <- connected(store)(ch =>
          fetch(
            ch,
            NonEmptyVector.one(LeiosFetchJob.BlockTxs[IO](p, within, unhooked, received.set))
          )
        )
        taken <- received.get
        // a client that receives with a bound of its own, above the answer of every transaction
        refused <- connected(store)(ch =>
          ch.send(encoded(LeiosFetch.Message.BlockTxsRequest(p, all))) *>
            ch.recv(4000000)(LeiosFetch.incremental(LeiosFetch.State.BlockTxs))
        )
      yield
        assertEquals(pipelined, (Right(()), None))
        assertEquals(taken, Vector.tabulate(31)(large))
        assert(refused._1.isLeft, s"the client was answered: ${refused._1}")
        assertEquals(
          refused._2,
          Some(
            NetworkError.LeiosFetchRefused(LeiosFetchRefusal.TxsRequestTooLarge(p, 500000L))
          )
        )
    }
  }

  test("the pipelined client refuses an answer of transactions over 550,000 bytes") {
    // a responder that answers any request of transactions with 35 of 16,000 bytes: 560,000 bytes,
    // over the limit of BlockTxs, which the store's handler would refuse to send
    def large(i: Int): Bytes = Bytes(Vector.tabulate(16000)(j => ((i + j) % 251 + 1).toByte))
    val p = EbPoint(slot(4), EbHash.fromBytes(Bytes(Vector.fill(32)(6))))
    val oversized = new LeiosFetchRequestHandler[IO]:
      def block(point: EbPoint)(using Raise[IO, NetworkError]): IO[Bytes] =
        IO.raiseError(new AssertionError("only transactions are asked for"))
      def blockTxs(point: EbPoint, bitmaps: TxBitmaps)(using
          Raise[IO, NetworkError]
      ): IO[Vector[Bytes]] = IO.pure(Vector.tabulate(35)(large))
    connectedTo(oversized)(ch =>
      fetch(
        ch,
        NonEmptyVector.one(LeiosFetchJob.BlockTxs[IO](p, bitmaps(0), unhooked, _ => IO.unit))
      )
    ).map { (client, _) =>
      client match
        case Left(NetworkError.IngressLimit(Protocols.LeiosFetch, bytes)) =>
          assert(bytes > LeiosFetch.BlockTxsByteLimit, bytes.toString)
        case other => fail(s"the pipelined client took the answer: $other")
    }
  }

  test("a transactions request goes on the wire as its jobs' offsets") {
    def job(offsets: Int*): LeiosJob =
      LeiosJob(
        NonEmptySet.of(offsets.head, offsets.tail*),
        BytesSize.wrap(1),
        JobCommitment.of(Vector.empty)
      )
    assertEquals(
      FetchClient.bitmaps(NonEmptyMap.of(0 -> job(0, 63), 1 -> job(64, 130))),
      Right(bitmaps(0, 63, 64, 130))
    )
  }

  test("a transaction's bytes are the ones inside its tag 24, as the reference hashes them") {
    val inner = tx(3)
    val wire = LeiosFetch.encode(LeiosFetch.Message.BlockTxs(Vector(inner)))
    val decoded = wire.flatMap(LeiosFetch.decodePrefix(LeiosFetch.State.BlockTxs, _))
    // `[4, [24(bytes)]]`: the tag's content is the transaction's encoding
    val tagged = Vector(0xd8.toByte, 0x18.toByte, (0x40 + inner.size).toByte) ++ inner.toArray
    assert(wire.exists(_.toArray.toSeq.endsWith(tagged)))
    assertEquals(decoded.map(_._1), Right(LeiosFetch.Message.BlockTxs(Vector(inner))))
    // and its job's commitment is over the hash of those bytes (`hashLeiosTx = hashTxBytes . cbor`)
    decoded.map(_._1) match
      case Right(LeiosFetch.Message.BlockTxs(Vector(got))) =>
        assertEquals(LeiosEb.hashTx(got), LeiosEb.hashTx(inner))
      case other => fail(s"not decoded: $other")
  }

  test("the W49 node-to-node wire numbers, pipeline depths and ingress limits agree") {
    // Ouroboros.Consensus.Network.Leios{Fetch,Notify} at d6856cd1 exports these values.
    // Its NodeToNode adapters allow a further ten percent ingress for framing.
    assertEquals((Protocols.LeiosNotify, LeiosNotify.MiniProtocolId), (18, 18))
    assertEquals((Protocols.LeiosFetch, LeiosFetch.MiniProtocolId), (19, 19))
    assertEquals(LeiosNotifyPipelined.PipelineDepth, 1000)
    assertEquals(LeiosFetchPipelined.Settings().depth, 150)
    val limits = IngressLimits.release11_1()
    assertEquals(limits(Protocols.LeiosNotify), 1536000L + 153600L)
    assertEquals(limits(Protocols.LeiosFetch), 60000000L + 6000000L)
  }
