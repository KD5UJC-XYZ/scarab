// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.network

import xyz.kd5ujc.scarab.protocol.TxSubmission2Fixtures
import xyz.kd5ujc.scarab.protocol.TxSubmission2Fixtures.given
import cats.effect.{Deferred, IO, Outcome, Ref, Resource}
import cats.effect.testkit.TestControl
import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.protocol.{ReferenceBuild, RelayOffer, TxSubmission2, TxSubmission2Engine}
import xyz.kd5ujc.scarab.protocol.ChainSync.Role
import xyz.kd5ujc.scarab.protocol.TxSubmission2.{Message, State}
import munit.ScalaCheckSuite
import org.scalacheck.Gen
import org.scalacheck.Prop.forAll
import scala.concurrent.duration.*

import Peers.*

class TxSubmissionLimitsSuite extends FailsOnUncaught with ScalaCheckSuite:
  private def id(n: Int): Bytes = Bytes(Vector.fill(31)(0.toByte) :+ n.toByte)
  private val all = Vector.tabulate(64)(n =>
    TxSubmissionClient.Held(id(n), 5, n + 1L, xyz.kd5ujc.scarab.protocol.Era.Conway)
  )
  private val source: TxSubmissionClient.Source[IO] = new TxSubmissionClient.Source[IO]:
    def reader = TxSubmission2Fixtures.structural
    def after(ticket: Long, max: Int) = IO.pure(all.filter(_.ticket > ticket).take(max))
    def awaitAfter(ticket: Long) = IO.unit
    def bodies(requests: Vector[(Bytes, Long)]) =
      TxSubmissionClient.immutableBodies[IO](_ => IO.pure(None))(requests)

  /** Transactions the structural reader frames: 3-member `[{}, {}, null]` for Shelley..Mary and
    * 4-member `[{}, {}, true, null]` for Alonzo..Dijkstra.
    */
  private val shelleyTransaction = Bytes(Vector(0x83, 0xa0, 0xa0, 0xf6).map(_.toByte))
  private val transaction = Bytes(Vector(0x84, 0xa0, 0xa0, 0xf5, 0xf6).map(_.toByte))
  private val holding: TxSubmissionClient.Source[IO] = new TxSubmissionClient.Source[IO]:
    def reader = TxSubmission2Fixtures.structural
    def after(ticket: Long, max: Int) = IO.pure(all.filter(_.ticket > ticket).take(max))
    def awaitAfter(ticket: Long) = IO.unit
    def bodies(requests: Vector[(Bytes, Long)]) =
      TxSubmissionClient.immutableBodies[IO](_ =>
        IO.pure(
          Some(
            xyz.kd5ujc.scarab.protocol.TxSubmission2
              .EraTx(xyz.kd5ujc.scarab.protocol.Era.Conway, transaction)
          )
        )
      )(requests)

  private def send(channel: MuxChannel[IO], state: State, role: Role, message: Message)(using
      Net
  ): IO[Unit] =
    TxSubmission2.encode(state, role, message).fold(e => fail(e.toString), channel.send)

  private def receive(channel: MuxChannel[IO], state: State, role: Role)(using Net): IO[Message] =
    channel.recvPrefix(TxSubmission2.maxMessageBytes(state))(
      TxSubmission2.decodePrefix(state, role, _)
    )

  test("the reference's byte and time limits cover every active state"):
    assertEquals(TxSubmission2.maxMessageBytes(State.Init), 65535)
    assertEquals(TxSubmission2.maxMessageBytes(State.Idle), 65535)
    List(State.Txs, State.Ids(true), State.Ids(false)).foreach { state =>
      assertEquals(TxSubmission2.maxMessageBytes(state), 2500000)
    }
    assertEquals(TxSubmission2.maxMessageBytes(State.Done), 0)
    assertEquals(TxSubmissionPolicy.timeLimit(State.Txs), Some(10.seconds))
    assertEquals(TxSubmissionPolicy.timeLimit(State.Ids(false)), Some(10.seconds))
    List(State.Init, State.Idle, State.Ids(true), State.Done).foreach { state =>
      assertEquals(TxSubmissionPolicy.timeLimit(state), None)
    }

  property("hostile request sequences preserve finite credit and FIFO acknowledgement"):
    val request = for
      blocking <- Gen.oneOf(true, false)
      ack <- Gen.choose(0, 12)
      count <- Gen.choose(0, 12)
    yield (blocking, ack, count)
    forAll(Gen.listOfN(300, request)) { requests =>
      val (_, valid) = requests.foldLeft((Vector.empty[Bytes], true)) {
        case ((held, valid), (blocking, ack, count)) =>
          val retained = held.size - ack
          val allowed = ack <= held.size && retained + count <= 10 &&
            (if blocking then retained == 0 && count > 0
             else retained > 0 && (ack > 0 || count > 0))
          val checked = TxSubmissionPolicy.acknowledge(held, blocking, ack, count)
          checked match
            case Left(_) => (held, valid && !allowed)
            case Right(rest) =>
              val next = rest ++ Vector.fill(count)(id(1))
              (next, valid && allowed && rest == held.drop(ack) && next.size <= 10)
      }
      valid
    }

  /** What a requester does to the window: offer ids of a small alphabet (so that an id is offered
    * again), acknowledge the oldest, or ask for some.
    */
  private enum Step:
    case Offer(ids: List[Int])
    case Acknowledge(count: Int)
    case Ask(picks: List[Int])

  private val step: Gen[Step] = Gen.frequency(
    3 -> Gen.choose(1, 4).flatMap(Gen.listOfN(_, Gen.choose(0, 2))).map(Step.Offer(_)),
    2 -> Gen.choose(0, 4).map(Step.Acknowledge(_)),
    4 -> Gen.choose(1, 3).flatMap(Gen.listOfN(_, Gen.choose(0, 9))).map(Step.Ask(_))
  )

  private type Window = Vector[TxSubmissionPolicy.Advertised[Bytes]]

  property("a requester that asks once per advertisement it holds is never refused"):
    // the requester keeps its own view, the advertisements by position, and asks for any of
    // those it has not asked for, one per id in a request, not necessarily the oldest
    forAll(Gen.listOfN(200, step)) { steps =>
      val (_, _, refusals) =
        steps.foldLeft((Vector.empty[(Int, Boolean)], Vector.empty: Window, 0)) {
          case ((mine, window, refusals), Step.Offer(ns)) =>
            val fresh = ns.take(TxSubmissionPolicy.MaxUnacknowledged - mine.size)
            (
              mine ++ fresh.map(_ -> false),
              window ++ fresh.map(n => TxSubmissionPolicy.Advertised(id(n))),
              refusals
            )
          case ((mine, window, refusals), Step.Acknowledge(n)) =>
            (mine.drop(n), window.drop(n), refusals)
          case ((mine, window, refusals), Step.Ask(picks)) =>
            val open = mine.indices.filterNot(mine(_)._2)
            val chosen = picks
              .flatMap(p => open.lift(p))
              .distinct
              .foldLeft(Vector.empty[Int])((kept, at) =>
                if kept.exists(mine(_)._1 == mine(at)._1) then kept else kept :+ at
              )
            if chosen.isEmpty then (mine, window, refusals)
            else
              TxSubmissionPolicy.bodies(TxSubmissionPolicy.BodiesRule.Advertisement)(
                window,
                chosen.map(at => id(mine(at)._1))
              ) match
                case Right(marked) =>
                  (
                    chosen.foldLeft(mine)((m, at) => m.updated(at, (m(at)._1, true))),
                    marked,
                    refusals
                  )
                case Left(_) => (mine, window, refusals + 1)
        }
      refusals == 0
    }

  property("no request sequence is served an id more often than it was advertised"):
    forAll(Gen.listOfN(200, step)) { steps =>
      val (_, offered, asked, bounded) =
        steps.foldLeft((Vector.empty: Window, Map.empty[Int, Int], Map.empty[Int, Int], true)) {
          case ((window, offered, asked, ok), Step.Offer(ns)) =>
            val fresh = ns.take(TxSubmissionPolicy.MaxUnacknowledged - window.size)
            (
              window ++ fresh.map(n => TxSubmissionPolicy.Advertised(id(n))),
              fresh.foldLeft(offered)((o, n) => o.updated(n, o.getOrElse(n, 0) + 1)),
              asked,
              ok
            )
          case ((window, offered, asked, ok), Step.Acknowledge(n)) =>
            (window.drop(n), offered, asked, ok)
          case ((window, offered, asked, ok), Step.Ask(picks)) =>
            val ns = picks.map(_ % 3)
            TxSubmissionPolicy.bodies(TxSubmissionPolicy.BodiesRule.Advertisement)(
              window,
              ns.toVector.map(id)
            ) match
              case Right(marked) =>
                val now = ns.foldLeft(asked)((a, n) => a.updated(n, a.getOrElse(n, 0) + 1))
                val within = now.forall((n, k) => k <= offered.getOrElse(n, 0)) &&
                  ns.distinct.size == ns.size
                (marked, offered, now, ok && within)
              case Left(_) => (window, offered, asked, ok)
        }
      bounded && asked.values.sum <= offered.values.sum
    }

  test("a request for an id is refused once all its advertisements were asked for"):
    val window: Window =
      Vector(0, 1, 0).map(n => TxSubmissionPolicy.Advertised(id(n)))
    val twice = for
      first <- TxSubmissionPolicy
        .bodies(TxSubmissionPolicy.BodiesRule.Advertisement)(window, Vector(id(0)))
      second <- TxSubmissionPolicy
        .bodies(TxSubmissionPolicy.BodiesRule.Advertisement)(first, Vector(id(0), id(1)))
    yield second
    assertEquals(twice.map(_.map(_.requested)), Right(Vector(true, true, true)))
    assertEquals(
      twice.flatMap(
        TxSubmissionPolicy.bodies(TxSubmissionPolicy.BodiesRule.Advertisement)(_, Vector(id(0)))
      ),
      Left(TxSubmissionPolicy.Violation.AlreadyRequested(id(0)))
    )
    assertEquals(
      TxSubmissionPolicy.bodies(TxSubmissionPolicy.BodiesRule.Advertisement)(window, Vector(id(2))),
      Left(TxSubmissionPolicy.Violation.RequestedUnavailableTx)
    )
    assertEquals(
      TxSubmissionPolicy
        .bodies(TxSubmissionPolicy.BodiesRule.Advertisement)(window, Vector(id(0), id(0))),
      Left(TxSubmissionPolicy.Violation.DuplicateTxIds(id(0)))
    )
    // acknowledging the oldest drops its mark with it; the later advertisement keeps its own
    assertEquals(
      twice
        .map(_.drop(1))
        .flatMap(
          TxSubmissionPolicy.bodies(TxSubmissionPolicy.BodiesRule.Advertisement)(_, Vector(id(0)))
        ),
      Left(TxSubmissionPolicy.Violation.AlreadyRequested(id(0)))
    )
    assertEquals(
      TxSubmissionPolicy
        .bodies(TxSubmissionPolicy.BodiesRule.Advertisement)(window, Vector(id(0)))
        .map(_.drop(1))
        .flatMap(
          TxSubmissionPolicy.bodies(TxSubmissionPolicy.BodiesRule.Advertisement)(_, Vector(id(0)))
        )
        .map(_.map(_.requested)),
      Right(Vector(false, true))
    )

  test("a client asked to end does so at a blocking request, with transactions there to offer"):
    // the wait for the request to end never completes, so the transactions always win the race
    val asked = TxSubmissionClient.Stop(IO.pure(true), IO.never[Unit])
    TestControl
      .executeEmbed(typed {
        linked(protocols = Set(4)).use { (client, server) =>
          for
            c <- client.channel(4)
            s <- server.channel(4)
            running <- typed(TxSubmissionClient.run(c, source, finish = Some(asked))).start
            _ <- receive(s, State.Init, Role.Client)
            _ <- send(s, State.Idle, Role.Server, Message.RequestIds(true, 0, 2))
            answer <- receive(s, State.Ids(true), Role.Client)
            _ <- running.cancel
          yield answer
        }
      })
      .map(answer => assertEquals(answer, Right(Message.Done)))

  test("the runtime rejects credit above 10, across replies"):
    TestControl
      .executeEmbed(typed {
        linked(protocols = Set(4)).use { (client, server) =>
          for
            c <- client.channel(4)
            s <- server.channel(4)
            running <- typed(TxSubmissionClient.run(c, source)).start
            _ <- receive(s, State.Init, Role.Client)
            _ <- send(s, State.Idle, Role.Server, Message.RequestIds(true, 0, 8))
            first <- receive(s, State.Ids(true), Role.Client)
            _ <- send(s, State.Idle, Role.Server, Message.RequestIds(false, 0, 2))
            second <- receive(s, State.Ids(false), Role.Client)
            _ <- send(s, State.Idle, Role.Server, Message.RequestIds(false, 0, 1))
            ended <- running.joinWithNever
          yield (first, second, ended)
        }
      })
      .map {
        case Right((Message.ReplyIds(first), Message.ReplyIds(second), ended)) =>
          assertEquals(first.size, 8)
          assertEquals(second.size, 2)
          assertEquals(
            ended,
            Left(
              NetworkError
                .TxSubmission(TxSubmissionPolicy.Violation.RequestedTooManyTxids(1, 10, 10))
            )
          )
        case other => fail(s"unexpected $other")
      }

  test("a TxSubmissionLogicV2 peer asking ten ids, then their ten bodies, is answered in full"):
    // the live case of #338: the V2 inbound of ouroboros-network 7732e7ec asks up to ten of each
    // (`Inbound/V2/Policy.hs:241-245`); the request for the bodies is written here as the
    // reference's codec writes it, not by Scarab's encoder
    def requestTxs(ids: Vector[Bytes]): Bytes =
      Bytes
        .fromHex("82029f" + ids.map(i => "82065820" + i.hex).mkString + "ff")
        .fold(e => fail(e.toString), identity)
    TestControl
      .executeEmbed(typed {
        linked(protocols = Set(4)).use { (client, server) =>
          for
            c <- client.channel(4)
            s <- server.channel(4)
            running <- typed(TxSubmissionClient.run(c, holding)).start
            _ <- receive(s, State.Init, Role.Client)
            _ <- send(s, State.Idle, Role.Server, Message.RequestIds(true, 0, 10))
            offered <- receive(s, State.Ids(true), Role.Client)
            ids = offered match
              case Message.ReplyIds(offers) => offers.map(_.transactionId)
              case other                    => fail(s"not a reply of ids: $other")
            _ <- s.send(requestTxs(ids))
            bodies <- receive(s, State.Txs, Role.Client)
            _ <- send(s, State.Idle, Role.Server, Message.RequestIds(true, 10, 1))
            more <- receive(s, State.Ids(true), Role.Client)
            _ <- send(s, State.Idle, Role.Server, Message.RequestIds(false, 0, 10))
            ended <- running.joinWithNever
          yield (ids, bodies, more, ended)
        }
      })
      .map {
        case Right((ids, Message.ReplyTxs(bodies), Message.ReplyIds(more), ended)) =>
          assertEquals(ids, (0 until 10).toVector.map(id))
          assertEquals(bodies, Vector.fill(10)(transaction))
          assertEquals(more.map(_.transactionId), Vector(id(10)))
          // the window of ten is the protocol's, still checked: one id outstanding and ten more
          // asked for is past it
          assertEquals(
            ended,
            Left(
              NetworkError
                .TxSubmission(TxSubmissionPolicy.Violation.RequestedTooManyTxids(10, 1, 10))
            )
          )
        case other => fail(s"unexpected $other")
      }

  test(
    "under TxOutboundV_2, as pool1's connections from version 16, the live case is answered too"
  ):
    // the w49 build's outbound answers a request past the window with what fits
    // (`Outbound.hs:137-150, 212-228`, ouroboros-network 7732e7ec)
    def requestTxs(ids: Vector[Bytes]): Bytes =
      Bytes
        .fromHex("82029f" + ids.map(i => "82065820" + i.hex).mkString + "ff")
        .fold(e => fail(e.toString), identity)
    TestControl
      .executeEmbed(typed {
        linked(protocols = Set(4)).use { (client, server) =>
          for
            c <- client.channel(4)
            s <- server.channel(4)
            running <- typed(
              TxSubmissionClient.run(
                c,
                holding,
                outbound = TxSubmissionPolicy.OutboundVersion.V2
              )
            ).start
            _ <- receive(s, State.Init, Role.Client)
            _ <- send(s, State.Idle, Role.Server, Message.RequestIds(true, 0, 10))
            offered <- receive(s, State.Ids(true), Role.Client)
            ids = offered match
              case Message.ReplyIds(offers) => offers.map(_.transactionId)
              case other                    => fail(s"not a reply of ids: $other")
            _ <- s.send(requestTxs(ids))
            bodies <- receive(s, State.Txs, Role.Client)
            _ <- send(s, State.Idle, Role.Server, Message.RequestIds(true, 10, 1))
            more <- receive(s, State.Ids(true), Role.Client)
            _ <- send(s, State.Idle, Role.Server, Message.RequestIds(false, 0, 10))
            fits <- receive(s, State.Ids(false), Role.Client)
            _ <- running.cancel
          yield (ids, bodies, more, fits)
        }
      })
      .map {
        case Right(
              (ids, Message.ReplyTxs(bodies), Message.ReplyIds(more), Message.ReplyIds(fits))
            ) =>
          assertEquals(ids, (0 until 10).toVector.map(id))
          assertEquals(bodies, Vector.fill(10)(transaction))
          assertEquals(more.map(_.transactionId), Vector(id(10)))
          // one id outstanding: nine fit the window
          assertEquals(fits.map(_.transactionId), (11 until 20).toVector.map(id))
        case other => fail(s"unexpected $other")
      }

  for (request, expected) <- List(
      Message.RequestIds(false, 0, 0) -> TxSubmissionPolicy.Violation.RequestedNothing,
      Message.RequestTxs(Vector(id(0), id(0))) -> TxSubmissionPolicy.Violation.DuplicateTxIds(
        id(0)
      ),
      Message.RequestTxs(Vector(id(63))) -> TxSubmissionPolicy.Violation.RequestedUnavailableTx
    )
  do
    test(s"runtime refuses ${expected.productPrefix} before looking up a body"):
      TestControl
        .executeEmbed(typed {
          linked(protocols = Set(4)).use { (client, server) =>
            for
              c <- client.channel(4)
              s <- server.channel(4)
              running <- typed(TxSubmissionClient.run(c, source)).start
              _ <- receive(s, State.Init, Role.Client)
              _ <- send(s, State.Idle, Role.Server, Message.RequestIds(true, 0, 1))
              _ <- receive(s, State.Ids(true), Role.Client)
              _ <- send(s, State.Idle, Role.Server, request)
              ended <- running.joinWithNever
            yield ended
          }
        })
        .map(result => assertEquals(result, Right(Left(NetworkError.TxSubmission(expected)))))

  test("the bytes of each reply's transactions are reported once it is sent"):
    TestControl
      .executeEmbed(for
        told <- Ref.of[IO, Vector[Long]](Vector.empty)
        result <- typed {
          linked(protocols = Set(4)).use { (client, server) =>
            for
              c <- client.channel(4)
              s <- server.channel(4)
              running <- typed(
                TxSubmissionClient.run(c, holding, served = Some(n => told.update(_ :+ n)))
              ).start
              _ <- receive(s, State.Init, Role.Client)
              _ <- send(s, State.Idle, Role.Server, Message.RequestIds(true, 0, 3))
              _ <- receive(s, State.Ids(true), Role.Client)
              _ <- send(s, State.Idle, Role.Server, Message.RequestTxs(Vector(id(0), id(2))))
              reply <- receive(s, State.Txs, Role.Client)
              _ <- send(s, State.Idle, Role.Server, Message.RequestTxs(Vector(id(1))))
              _ <- receive(s, State.Txs, Role.Client)
              _ <- send(s, State.Idle, Role.Server, Message.RequestIds(false, 0, 0))
              ended <- running.joinWithNever
            yield (reply, ended)
          }
        }
        reported <- told.get
      yield (result, reported))
      .map { (result, reported) =>
        assertEquals(
          result,
          Right(
            (
              Message.ReplyTxs(Vector(transaction, transaction)),
              Left(NetworkError.TxSubmission(TxSubmissionPolicy.Violation.RequestedNothing))
            )
          )
        )
        assertEquals(reported, Vector(2L * transaction.size, transaction.size.toLong))
      }

  /** A profile with the reference's byte limits and no batch cap of its own, so that only the reply
    * bound limits what one reply carries. Ids and bodies are single CBOR byte strings.
    */
  private val wide: TxSubmission2Engine.Codec[Bytes, Bytes] =
    TxSubmission2Engine
      .fromCodecs[Bytes, Bytes](
        maxOriginalBytes = 2500000,
        maxAdvertisedSize = 0xffffffffL,
        maxMessageBytes = {
          case State.Init | State.Idle  => 65535
          case State.Ids(_) | State.Txs => 2500000
          case State.Done               => 0
        },
        encodeId = Right(_),
        decodeId = Right(_),
        encodeBody = Right(_),
        decodeBody = Right(_),
        checkOffer = _ => Right(()),
        advertisedSize = n => Right(n.toLong),
        bodyId = Right(_)
      )
      .fold(error => fail(error.message), identity)

  private val wideRules = new TxSubmission2Runtime.Rules[Bytes]:
    def acknowledge[A](
        unacked: Vector[A],
        blocking: Boolean,
        ack: Int,
        request: Int,
        version: TxSubmissionPolicy.OutboundVersion
    ) =
      TxSubmissionPolicy.acknowledge(unacked, blocking, ack, request, version)
    def bodies(rule: TxSubmissionPolicy.BodiesRule)(
        unacked: Vector[TxSubmission2Runtime.Advertised[Bytes]],
        ids: Vector[Bytes]
    ) =
      TxSubmissionPolicy.bodies(rule)(unacked, ids)
    def offers(ids: Vector[Bytes], requested: Int) = TxSubmissionPolicy.offers(ids, requested)

  /** A CBOR byte string of `n` bytes, all `fill`. */
  private def byteString(n: Int, fill: Int): Bytes =
    Bytes(
      Vector(0x5a.toByte) ++ java.nio.ByteBuffer.allocate(4).putInt(n).array().toVector ++
        Vector.fill(n)(fill.toByte)
    )

  test("a reply carries the requested bodies only while it stays within the receiver's limit"):
    val large = Vector.tabulate(3)(n => byteString(1000000, n))
    val ids = Vector.tabulate(3)(n => Bytes(Vector(0x41.toByte, n.toByte)))
    val wideSource = new TxSubmission2Runtime.Source[IO, Bytes, Bytes]:
      private val held =
        ids.zip(large).zipWithIndex.map { case ((i, b), n) =>
          TxSubmission2Runtime.Held(i, b.size, n + 1L)
        }
      def after(ticket: Long, max: Int) = IO.pure(held.filter(_.ticket > ticket).take(max))
      def awaitAfter(ticket: Long) = IO.unit
      def bodies(requests: Vector[(Bytes, Long)]) =
        TxSubmission2Runtime.immutableBodies[IO, Bytes, Bytes](id =>
          IO.pure(ids.indexOf(id) match
            case -1 => None
            case n  => Some(large(n)))
        )(requests)
    def put(
        channel: MuxChannel[IO],
        state: State,
        message: TxSubmission2Engine.Message[Bytes, Bytes]
    )(using
        Net
    ): IO[Unit] = wide.encode(state, Role.Server, message).fold(e => fail(e.toString), channel.send)
    def take(channel: MuxChannel[IO], state: State)(using Net) =
      channel.recvPrefix(wide.maxMessageBytes(state))(wide.decodePrefix(state, Role.Client, _))
    TestControl
      .executeEmbed(typed {
        linked(
          protocols = Set(4),
          server = Mux.Config(
            role = Mux.Role.Responder,
            ingress = IngressLimits.Ingress.symmetric(_ => 4000000L)
          )
        ).use { (client, server) =>
          for
            c <- client.channel(4)
            s <- server.channel(4)
            running <- typed(
              TxSubmission2Runtime.client(
                c,
                wideSource,
                wide,
                wideRules,
                None,
                _ => xyz.kd5ujc.scarab.protocol.ProtocolError.UnknownTxSubmission2TagStateArity,
                TxSubmissionPolicy.OutboundVersion.V1,
                TxSubmissionPolicy.BodiesRule.Advertisement
              )
            ).start
            _ <- take(s, State.Init)
            _ <- put(s, State.Idle, TxSubmission2Engine.Message.RequestIds(true, 0, 3))
            _ <- take(s, State.Ids(true))
            _ <- put(s, State.Idle, TxSubmission2Engine.Message.RequestTxs(ids))
            reply <- IO.race(take(s, State.Txs), running.joinWithNever)
            _ <- running.cancel
          yield reply
        }
      })
      .map(result =>
        assertEquals(
          result.map(_.left.map {
            case TxSubmission2Engine.Message.ReplyTxs(originals) =>
              (originals.map(_.size), originals == large.take(2))
            case _ => (Vector.empty, false)
          }),
          Right(Left((Vector(1000005, 1000005), true)))
        )
      )

  test("the reply bound counts the reply's framing and keeps the longest prefix within it"):
    assertEquals(TxSubmissionPolicy.ReplyByteLimit, 2500000L)
    assertEquals(TxSubmissionPolicy.replyWithin(Vector.empty), 0)
    assertEquals(TxSubmissionPolicy.replyWithin(Vector(2499996L)), 1)
    assertEquals(TxSubmissionPolicy.replyWithin(Vector(2499997L)), 0)
    assertEquals(TxSubmissionPolicy.replyWithin(Vector(1L, 2499996L, 1L)), 1)
    // the largest reply the window allows: ten bodies of 65,540 bytes
    assertEquals(TxSubmissionPolicy.replyWithin(Vector.fill(10)(65549L)), 10)
    assertEquals(TxSubmission2.advertisedSize(TxSubmission2.MaxOriginalBytes), Right(65549L))

  /** What the inbound side does when a peer offers one transaction of `size` bytes at its
    * advertised size, nine bytes more, and delivers it if asked: the sizes of the transactions it
    * submitted once it asks for more ids, none where it passed the offer over, or the error its
    * connection ends with. The transaction is one the structural reader frames,
    * `[{0: bytes}, {}, true, null]`, in Conway's `GenTx`.
    */
  private def delivered(size: Int): IO[Either[NetworkError, Either[NetworkError, Vector[Int]]]] =
    import xyz.kd5ujc.scarab.crypto.Blake2b
    import xyz.kd5ujc.scarab.protocol.{Era, ProtocolError}
    def hex(s: String): Bytes = Bytes.fromHex(s).fold(e => fail(e.message), identity)
    def word32(n: Int): Bytes = Bytes.fromArray(java.nio.ByteBuffer.allocate(4).putInt(n).array())
    val body = hex("a1005a") ++ word32(size - 11) ++ Bytes(Vector.fill(size - 11)(0.toByte))
    val tx = hex("84") ++ body ++ hex("a0f5f6")
    assertEquals(tx.size, size)
    val offer =
      hex("82019f8282065820") ++ Blake2b.hash256.hash(body) ++ hex("1a") ++ word32(size + 9) ++
        hex("ff")
    val reply = hex("82039f8206d8185a") ++ word32(size) ++ tx ++ hex("ff")
    assertEquals(reply.size, size + 13)
    val eraCodec = TxSubmission2.eraCodec(TxSubmission2Fixtures.structural)
    val idle = eraCodec.muxIncremental(State.Idle, Role.Server)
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
          submitted <- Ref.of[IO, Vector[Int]](Vector.empty)
          sink = new TxSubmission2Runtime.Sink[IO, TxSubmission2.EraTxId, TxSubmission2.EraTx]:
            def known(tid: TxSubmission2.EraTxId): IO[Boolean] = IO.pure(false)
            def submit(reply: TxSubmission2Runtime.Reply[TxSubmission2.EraTx])(using
                cats.mtl.Raise[IO, NetworkError]
            ): IO[Unit] =
              submitted.update(_ ++ reply.ready.collect {
                case TxSubmission2.EraTx(Era.Conway, original) => original.size
              })
          result <- Resource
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
            .use { running =>
              val peer = typed {
                for
                  _ <- c.send(hex("8106"))
                  _ <- c.recv(TxSubmission2.maxMessageBytes(State.Idle))(idle)
                  _ <- c.send(offer)
                  asked <- c.recv(TxSubmission2.maxMessageBytes(State.Idle))(idle)
                  _ <- asked match
                    case TxSubmission2Engine.Message.RequestTxs(ids) =>
                      assertEquals(
                        ids,
                        Vector(TxSubmission2.EraTxId(Era.Conway, Blake2b.hash256.hash(body)))
                      )
                      c.send(reply) *> c.recv(TxSubmission2.maxMessageBytes(State.Idle))(idle).void
                    // the offer is passed over: its id is acknowledged and more are asked for
                    case TxSubmission2Engine.Message.RequestIds(true, 1, _) => IO.unit
                    case other =>
                      IO(fail(s"neither the transaction nor more ids asked for: $other"))
                  sizes <- submitted.get
                yield sizes
              }
              IO.race(running.joinWithNever, peer).map {
                case Left(ended)        => ended.flatMap(_ => fail("the inbound side ended"))
                case Right(Right(took)) => Right(took)
                case Right(Left(error)) => fail(s"the peer's side failed: $error")
              }
            }
        yield result
      }
    }

  // A transaction of 65,536 bytes to the ledger is 65,537 on the wire in its form with the
  // validity flag, and is carried; the bound is `TxSubmission2.MaxOriginalBytes`.
  test("a delivered transaction a byte over 65,536 is read and submitted"):
    delivered(65537).map(got => assertEquals(got, Right(Right(Vector(65537)))))

  test("a delivered transaction of the codec's bound is read and submitted"):
    delivered(65540).map(got => assertEquals(got, Right(Right(Vector(65540)))))

  // The advertised size of a transaction of 65,536 bytes or more is nine bytes more than its own.
  // An offer above `TxSubmission2.MaxAdvertisedSize`, 65,552, is passed over and the peer kept; the
  // ceiling does not rise with the codec's bound.
  test("an offer of an advertised size past the ceiling is passed over, and more ids asked for"):
    assertEquals(TxSubmission2.MaxAdvertisedSize, 65552L)
    delivered(65544).map(got => assertEquals(got, Right(Right(Vector.empty))))

  test("a delivered transaction a byte past the codec's bound ends the connection"):
    delivered(65541).map(got =>
      assertEquals(
        got,
        Right(
          Left(
            NetworkError.Decode(
              TxSubmission2.MiniProtocolId,
              xyz.kd5ujc.scarab.protocol.ProtocolError.StringLimitExceeded
            )
          )
        )
      )
    )

  test("credit is checked before any body is looked up; invalid numeric callers stay typed"):
    assertEquals(
      TxSubmissionPolicy.acknowledge(Vector.empty, true, 0, 65535),
      Left(TxSubmissionPolicy.Violation.RequestedTooManyTxids(65535, 0, 10))
    )
    List(-1, 65536, Int.MaxValue).foreach { count =>
      assertEquals(
        TxSubmissionPolicy.acknowledge(Vector.empty, true, 0, count),
        Left(TxSubmissionPolicy.Violation.Counts(0, count))
      )
    }

  /** Offers `id(0)`, `id(1)`, then `id(0)` again under a later ticket, as a mempool that took the
    * transaction back after it left holds it.
    */
  private def readmitting(
      onBodies: Vector[(Bytes, Long)] => IO[Unit]
  ): TxSubmissionClient.Source[IO] =
    new TxSubmissionClient.Source[IO]:
      private val held = Vector(0, 1, 0).zipWithIndex.map { (n, at) =>
        TxSubmissionClient.Held(
          id(n),
          transaction.size,
          at + 1L,
          xyz.kd5ujc.scarab.protocol.Era.Conway
        )
      }
      def reader = TxSubmission2Fixtures.structural
      def after(ticket: Long, max: Int) = IO.pure(held.filter(_.ticket > ticket).take(max))
      def awaitAfter(ticket: Long) = IO.unit
      def bodies(requests: Vector[(Bytes, Long)]) =
        onBodies(requests) *>
          TxSubmissionClient.immutableBodies[IO](_ =>
            IO.pure(
              Some(
                xyz.kd5ujc.scarab.protocol.TxSubmission2
                  .EraTx(xyz.kd5ujc.scarab.protocol.Era.Conway, transaction)
              )
            )
          )(requests)

  /** Sends `requests` to the offering side one at a time, each after the answer to the one before:
    * the answers, and how the side ended if it ended.
    */
  private def converse(
      offering: TxSubmissionClient.Source[IO],
      requests: List[Message],
      rule: TxSubmissionPolicy.BodiesRule = TxSubmissionPolicy.BodiesRule.Advertisement,
      outbound: TxSubmissionPolicy.OutboundVersion = TxSubmissionPolicy.OutboundVersion.V1
  ): IO[Either[NetworkError, (Vector[Message], Option[Either[NetworkError, Unit]])]] =
    TestControl.executeEmbed(typed {
      linked(protocols = Set(4)).use { (client, server) =>
        for
          c <- client.channel(4)
          s <- server.channel(4)
          running <- typed(
            TxSubmissionClient.run(c, offering, outbound = outbound, bodiesRule = rule)
          ).start
          _ <- receive(s, State.Init, Role.Client)
          result <- requests.foldLeftM(
            (Vector.empty[Message], Option.empty[Either[NetworkError, Unit]])
          ) {
            case (done @ (_, Some(_)), _) => IO.pure(done)
            case ((answers, None), request) =>
              val answer = request match
                case Message.RequestIds(blocking, _, _) => State.Ids(blocking)
                case _                                  => State.Txs
              send(s, State.Idle, Role.Server, request) *>
                IO.race(receive(s, answer, Role.Client), running.joinWithNever).map {
                  case Left(reply)  => (answers :+ reply, None)
                  case Right(ended) => (answers, Some(ended))
                }
          }
          _ <- running.cancel
        yield result
      }
    })

  private val served = Message.ReplyTxs(Vector(transaction))
  private def refused(n: Int) =
    Some(Left(NetworkError.TxSubmission(TxSubmissionPolicy.Violation.AlreadyRequested(id(n)))))

  test("a body asked for again under the same advertisement ends the connection"):
    converse(
      holding,
      List(
        Message.RequestIds(true, 0, 1),
        Message.RequestTxs(Vector(id(0))),
        Message.RequestTxs(Vector(id(0)))
      )
    ).map(result =>
      assertEquals(
        result,
        Right((Vector(Message.ReplyIds(Vector(RelayOffer(id(0), 10))), served), refused(0)))
      )
    )

  test("an id advertised twice in the window is served once per advertisement, and no more"):
    // the order of the reference's default inbound side (`Inbound/V1.hs` 291-292, 365-375, 417-447):
    // the omitted or served first advertisement is acknowledged locally, the id offered again is
    // asked for before that acknowledgement is sent
    for
      recorded <- IO.ref(Vector.empty[(Bytes, Long)])
      result <- converse(
        readmitting(reqs => recorded.update(_ ++ reqs)),
        List(
          Message.RequestIds(true, 0, 2),
          Message.RequestTxs(Vector(id(0))),
          Message.RequestIds(false, 0, 1),
          Message.RequestTxs(Vector(id(0))),
          Message.RequestTxs(Vector(id(1))),
          Message.RequestIds(false, 1, 0),
          Message.RequestTxs(Vector(id(0)))
        )
      )
      tickets <- recorded.get
    yield
      assertEquals(tickets, Vector((id(0), 1L), (id(0), 3L), (id(1), 2L)))
      assertEquals(
        result,
        Right(
          (
            Vector(
              Message.ReplyIds(Vector(RelayOffer(id(0), 10), RelayOffer(id(1), 10))),
              served,
              Message.ReplyIds(Vector(RelayOffer(id(0), 10))),
              served,
              served,
              Message.ReplyIds(Vector.empty)
            ),
            refused(0)
          )
        )
      )

  test("acknowledgement drops the advertisements with their marks, and only those"):
    for
      recorded <- IO.ref(Vector.empty[(Bytes, Long)])
      result <- converse(
        readmitting(reqs => recorded.update(_ ++ reqs)),
        List(
          Message.RequestIds(true, 0, 1),
          Message.RequestTxs(Vector(id(0))),
          Message.RequestIds(true, 1, 2),
          Message.RequestTxs(Vector(id(0))),
          Message.RequestIds(false, 1, 0),
          Message.RequestTxs(Vector(id(0)))
        )
      )
      tickets <- recorded.get
    yield
      assertEquals(tickets, Vector((id(0), 1L), (id(0), 3L)))
      assertEquals(
        result,
        Right(
          (
            Vector(
              Message.ReplyIds(Vector(RelayOffer(id(0), 10))),
              served,
              Message.ReplyIds(Vector(RelayOffer(id(1), 10), RelayOffer(id(0), 10))),
              served,
              Message.ReplyIds(Vector.empty)
            ),
            refused(0)
          )
        )
      )

  /** The offering side's mempool in the reference's cases, of the transactions `numbered(k)` for
    * `k` below `count`, at tickets 1, 2, ...: a body is the one held at the ticket asked for,
    * whatever the id, as `mempoolLookupTx` finds it by its index alone
    * (`TxSubmission/Mempool/Simple.hs` 121-122, ouroboros-network b658ab88), and none where no
    * transaction is held there any more. With `readding`, each transaction leaves the mempool and
    * is added again under a fresh ticket once, right after it was first offered (`reAddAnnounced`,
    * ouroboros-network f4bf3dd0 `tests/lib/Test/Ouroboros/Network/TxSubmission/Outbound.hs`
    * 351-401; 399-449 at b658ab88). The tickets it was asked for are recorded in `asked`.
    */
  private def mempool(
      count: Int,
      readding: Boolean,
      asked: Vector[(Bytes, Long)] => IO[Unit] = _ => IO.unit
  ): IO[TxSubmissionClient.Source[IO]] =
    import xyz.kd5ujc.scarab.protocol.Era.Conway
    // each transaction at its ticket, in order; one above `count` was added again
    IO.ref(Vector.tabulate(count)(k => (k + 1L, k))).map { held =>
      new TxSubmissionClient.Source[IO]:
        def reader = TxSubmission2Fixtures.structural
        def after(ticket: Long, max: Int) =
          held.modify { now =>
            val offered = now.filter(_._1 > ticket).take(max)
            val (moved, kept) =
              now.partition(tx => readding && tx._1 <= count && offered.contains(tx))
            val next = now.map(_._1).max + 1
            val added = moved.zipWithIndex.map { case ((_, k), at) => (next + at, k) }
            (kept ++ added, offered.map((at, k) => TxSubmissionClient.Held(id(k), 5, at, Conway)))
          }
        def awaitAfter(ticket: Long) = IO.unit
        def bodies(requests: Vector[(Bytes, Long)]) =
          asked(requests) *> held.get.map(now =>
            requests.flatMap((_, ticket) =>
              now.collectFirst { case (`ticket`, k) =>
                xyz.kd5ujc.scarab.protocol.TxSubmission2.EraTx(Conway, numbered(k))
              }
            )
          )
    }

  /** A transaction the structural reader frames, `[{0: k}, {}, true, null]`, one for each `k` of 0
    * to 23.
    */
  private def numbered(k: Int): Bytes =
    Bytes(Vector(0x84, 0xa1, 0x00, k, 0xa0, 0xf5, 0xf6).map(_.toByte))

  private def duplicate(n: Int) =
    Some(Left(NetworkError.TxSubmission(TxSubmissionPolicy.Violation.DuplicateTxIds(id(n)))))

  /** The requests for ids, `count` at a time, that take the side offering `n` transactions, each
    * offered again once, through all `2 * n` offers, with the ids each is answered with, as the
    * reference's `scriptedInbound` asks (291-298, 366-383 at b658ab88): the first blocking and
    * answered with at most the `n` held until then, the others for what is still to come, none
    * acknowledging.
    */
  private def announcing(n: Int, count: Int): Vector[(Message, Vector[Int])] =
    val (first, rest) = (Vector.range(0, n) ++ Vector.range(0, n)).splitAt(count.min(n))
    (Message.RequestIds(true, 0, count), first) +:
      rest.grouped(count).map(ids => (Message.RequestIds(false, 0, ids.size), ids)).toVector

  private def offered(ids: Vector[Int]): Message =
    Message.ReplyIds(ids.map(k => RelayOffer(id(k), 10)))

  /** The reference's cases for a transaction offered again, `Outbound.hs` of its tests at
    * ouroboros-network f4bf3dd0, which cardano-node 11.2.4 links and which has one outbound side,
    * and at b658ab88, rc-2026w51's, which runs each under both `TxOutboundVersion` s
    * (`ArbTxOutboundVersion`, 516-576): for every number of transactions and of ids a request that
    * the window of 10 holds, with the rule the node takes for the build.
    */
  private val byEntry = List(
    ReferenceBuild.Release11_2 -> TxSubmissionPolicy.OutboundVersion.V1,
    ReferenceBuild.Leios -> TxSubmissionPolicy.OutboundVersion.V1,
    ReferenceBuild.Leios -> TxSubmissionPolicy.OutboundVersion.V2
  )

  for (build, outbound) <- byEntry do
    val rule = NodeToNode.Settings().offering(build).txBodies
    val under = s"under $build, outbound $outbound,"
    // the transactions offered, and the ids a request asks for: up to both offers of each, so also
    // more than the first reply can hold
    def batches(most: Int) =
      (1 to most).toList.flatMap(n => (1 to (2 * n).min(10)).toList.map((n, _)))

    test(s"$under a re-announced batch is served from its newer entries"):
      // `prop_reAnnouncedTxServed`: each transaction left the mempool and was added again, so the
      // window holds each id twice; asked for the whole batch twice, the side serves nothing from
      // the older entries, then every transaction from the newer ones
      batches(5).traverse_ { (n, count) =>
        val batch = Vector.range(0, n)
        val (asks, replies) = announcing(n, count).unzip
        for
          recorded <- IO.ref(Vector.empty[Vector[(Bytes, Long)]])
          source <- mempool(n, readding = true, r => recorded.update(_ :+ r))
          result <- converse(
            source,
            asks.toList ++ List.fill(2)(Message.RequestTxs(batch.map(id))),
            rule,
            outbound
          )
          tickets <- recorded.get
        yield
          assertEquals(
            tickets,
            Vector(
              batch.map(k => (id(k), k + 1L)),
              batch.map(k => (id(k), n + k + 1L))
            ),
            s"$n, $count a request"
          )
          assertEquals(
            result,
            Right(
              (
                replies.map(offered) ++
                  Vector(Message.ReplyTxs(Vector.empty), Message.ReplyTxs(batch.map(numbered))),
                None
              )
            ),
            s"$n, $count a request"
          )
      }

    test(s"$under a body asked for again is the reference's duplicate"):
      // `prop_duplicateRequestRejected`: the ids of the first reply are asked for and served, then
      // the first of them again
      batches(10).traverse_ { (n, count) =>
        val first = Vector.range(0, count.min(n))
        mempool(n, readding = false)
          .flatMap(
            converse(
              _,
              List(
                Message.RequestIds(true, 0, count),
                Message.RequestTxs(first.map(id)),
                Message.RequestTxs(Vector(id(0)))
              ),
              rule,
              outbound
            )
          )
          .map(result =>
            assertEquals(
              result,
              Right(
                (Vector(offered(first), Message.ReplyTxs(first.map(numbered))), duplicate(0))
              ),
              s"$n, $count a request"
            )
          )
      }

    test(s"$under acknowledging the older entry keeps the newer one asked for"):
      // `prop_ackOlderEntry`: asked for before and after it was offered again, the id has two
      // entries asked for; acknowledging the older leaves the newer, so a third request is refused
      batches(5).traverse_ { (n, count) =>
        val all = announcing(n, count)
        // as far as the reply that offers the first id for the second time
        val again = all.tail.indexWhere(_._2.contains(0))
        val (asks, replies) = all.take(again + 2).unzip
        mempool(n, readding = true)
          .flatMap(
            converse(
              _,
              asks.take(1).toList ++ List(Message.RequestTxs(Vector(id(0)))) ++ asks.drop(1) ++
                List(
                  Message.RequestTxs(Vector(id(0))),
                  Message.RequestIds(false, 1, 0),
                  Message.RequestTxs(Vector(id(0)))
                ),
              rule,
              outbound
            )
          )
          .map(result =>
            assertEquals(
              result,
              Right(
                (
                  replies.take(1).map(offered) ++ Vector(Message.ReplyTxs(Vector.empty)) ++
                    replies.drop(1).map(offered) ++
                    Vector(Message.ReplyTxs(Vector(numbered(0))), offered(Vector.empty)),
                  duplicate(0)
                )
              ),
              s"$n, $count a request"
            )
          )
      }

    test(
      s"$under the node's collecting side is served a transaction offered again, and refused none"
    ):
      // what Scarab asks a peer with this rule for: each offer once, before it acknowledges it, so
      // the third offer, the first transaction's second, is asked for by its own entry
      import xyz.kd5ujc.scarab.protocol.Era
      import xyz.kd5ujc.scarab.protocol.TxSubmission2.EraTx
      val offers = Vector(0, 1, 0).zipWithIndex.map { (k, at) =>
        val tx = numbered(k)
        // its body, `{0: k}`
        val body = Bytes(Vector(0xa1, 0x00, k).map(_.toByte))
        TxSubmissionClient.Held(
          xyz.kd5ujc.scarab.crypto.Blake2b.hash256.hash(body),
          tx.size,
          at + 1L,
          Era.Conway
        ) -> tx
      }
      TestControl
        .executeEmbed(for
          asked <- IO.ref(Vector.empty[Long])
          taken <- IO.ref(Vector.empty[Bytes])
          over <- IO.deferred[Unit]
          source = new TxSubmissionClient.Source[IO]:
            def reader = TxSubmission2Fixtures.structural
            def after(ticket: Long, max: Int) =
              IO.pure(offers.map(_._1).filter(_.ticket > ticket).take(max))
            def awaitAfter(ticket: Long) =
              IO.whenA(ticket >= offers.size)(over.complete(()) *> IO.never)
            def bodies(requests: Vector[(Bytes, Long)]) =
              asked
                .update(_ ++ requests.map(_._2))
                .as(offers.collect {
                  case (held, tx) if requests.contains((held.id, held.ticket)) =>
                    EraTx(held.era, tx)
                })
          sink = new TxSubmissionServer.Sink[IO]:
            def reader = TxSubmission2Fixtures.structural
            def known(txId: Bytes) = IO.pure(false)
            def submit(originals: Vector[EraTx])(using cats.mtl.Raise[IO, NetworkError]) =
              taken.update(_ ++ originals.map(_.original)).as(0)
          ended <- typed(linked(protocols = Set(4)).use { (client, server) =>
            for
              c <- client.channel(4)
              s <- server.channel(4)
              both <- (
                typed(
                  TxSubmissionClient
                    .run(
                      c,
                      source,
                      Some(TxSubmissionClient.Stop.on(over)),
                      outbound = outbound,
                      bodiesRule = rule
                    )
                ),
                typed(TxSubmissionServer.run(s, sink, TxSubmissionServer.Settings(2)))
              ).parTupled
            yield both
          })
          tickets <- asked.get
          bodies <- taken.get
        yield (ended, tickets, bodies))
        .map(
          assertEquals(
            _,
            (Right((Right(()), Right(()))), Vector(1L, 2L, 3L), offers.map(_._2))
          )
        )

  test("the server asks for nothing until its initial delay after the peer's MsgInit has passed"):
    val sink = new TxSubmissionServer.Sink[IO]:
      def reader = TxSubmission2Fixtures.structural
      def known(txId: Bytes) = IO.pure(false)
      def submit(originals: Vector[TxSubmission2.EraTx])(using cats.mtl.Raise[IO, NetworkError]) =
        IO.pure(0)
    // the wait is counted from the peer's message, sent 5 s after the server, started at 0, has begun
    // to wait for it (`tick` runs what is ready and moves no time)
    def asked(delay: DiffTime) =
      for
        ready <- Deferred[IO, Unit]
        clock <- TestControl.execute(typed {
          linked(protocols = Set(4)).use { (client, server) =>
            for
              c <- client.channel(4)
              s <- server.channel(4)
              settings = TxSubmissionServer.Settings(initDelay = delay)
              at <- Resource
                .make(typed(TxSubmissionServer.run(s, sink, settings)).start)(_.cancel)
                .surround(
                  ready.get *> send(c, State.Init, Role.Client, Message.Init) *>
                    receive(c, State.Idle, Role.Server) *> IO.monotonic
                )
            yield at
          }
        })
        _ <- clock.tick *> clock.advanceAndTick(5.seconds) *> ready.complete(()) *> clock.tickAll
        ended <- clock.results.map {
          case Some(Outcome.Succeeded(result)) => result
          case other                           => fail(s"the server was not heard: $other")
        }
      yield ended
    List(
      DiffTime.of(60.seconds) -> 65.seconds,
      DiffTime.Zero -> 5.seconds,
      DiffTime.of(-(1.second)) -> 5.seconds
    ).traverse_((delay, expected) => asked(delay).map(assertEquals(_, Right(expected))))

  for unexpected <- List(false, true) do
    test(s"uncaught local source ${if unexpected then "bug" else "IOException"} remains a defect"):
      val cause =
        if unexpected then new IllegalStateException("injected backend defect")
        else new java.io.IOException("injected closure")
      val broken = new TxSubmissionClient.Source[IO]:
        def reader = TxSubmission2Fixtures.structural
        def after(ticket: Long, max: Int) = IO.pure(Vector.empty)
        def awaitAfter(ticket: Long) = IO.raiseError[Unit](cause)
        def bodies(requests: Vector[(Bytes, Long)]) =
          TxSubmissionClient.immutableBodies[IO](_ => IO.pure(None))(requests)
      TestControl
        .executeEmbed(typed {
          linked(protocols = Set(4)).use { (client, server) =>
            TxSubmissionClient.background(client, broken).use { _ =>
              for
                s <- server.channel(4)
                _ <- receive(s, State.Init, Role.Client)
                _ <- send(s, State.Idle, Role.Server, Message.RequestIds(true, 0, 1))
                closed <- client.closed
              yield closed
            }
          }
        })
        .map(result => assertEquals(result, Right(NetworkError.Defect(cause))))

  test("actual bearer IOException remains a typed transport closure through the transaction fiber"):
    val cause = new java.io.IOException("injected transport closure")
    val transport = new Bearer[IO]:
      def reads = fs2.Stream.never[IO]
      def write(value: fs2.Chunk[Byte]) = IO.raiseError[Unit](cause)
      def close = IO.unit
    TestControl
      .executeEmbed(typed {
        Mux.resource(transport, Set(4)).use { mux =>
          TxSubmissionClient.backgroundFinishing(mux, source).use { client =>
            for
              ended <- mux.closed
              finished <- client.finish(1.second)
            yield (ended, finished)
          }
        }
      })
      .map(result =>
        assertEquals(
          result,
          Right(
            (
              NetworkError.BearerClosed(NetworkError.Closure.Transport("bearer failed", cause)),
              false
            )
          )
        )
      )

  test(
    "server takes a transaction sent under another era than its id was offered under across all transitions"
  ):
    import xyz.kd5ujc.scarab.protocol.{Era, TxSubmission2Engine}
    import xyz.kd5ujc.scarab.protocol.TxSubmission2.{EraTx, EraTxId}
    val reader = TxSubmission2Fixtures.structural
    val eras = TxSubmission2.eraCodec(reader)
    val id = xyz.kd5ujc.scarab.crypto.Blake2b.hash256.hash(Bytes(Vector(0xa0.toByte)))
    def put(
        channel: MuxChannel[IO],
        state: State,
        message: TxSubmission2Engine.Message[EraTxId, EraTx]
    )(using
        Net
    ) = eras.encode(state, Role.Client, message).fold(e => fail(e.toString), channel.send)
    val transitions = Vector(
      Era.Shelley -> Era.Allegra,
      Era.Allegra -> Era.Mary,
      Era.Mary -> Era.Alonzo,
      Era.Alonzo -> Era.Babbage,
      Era.Babbage -> Era.Conway,
      Era.Conway -> Era.Dijkstra
    )
    assertEquals(
      TxSubmission2Fixtures.structural.body(transaction, Era.Allegra),
      Left(xyz.kd5ujc.scarab.protocol.ProtocolError.ExpectedConwayTransactionMembers)
    )
    assertEquals(
      TxSubmission2Fixtures.structural.body(transaction, Era.Mary),
      Left(xyz.kd5ujc.scarab.protocol.ProtocolError.ExpectedConwayTransactionMembers)
    )
    transitions.traverse_ { (from, to) =>
      val replyTx = to match
        case Era.Shelley | Era.Allegra | Era.Mary => shelleyTransaction
        case _                                    => transaction
      TestControl
        .executeEmbed(for
          taken <- Ref.of[IO, Vector[EraTx]](Vector.empty)
          sink = new TxSubmissionServer.Sink[IO]:
            def reader = TxSubmission2Fixtures.structural
            def known(txId: Bytes) = IO.pure(false)
            def submit(originals: Vector[EraTx])(using
                cats.mtl.Raise[IO, xyz.kd5ujc.scarab.network.NetworkError]
            ) = taken.update(_ ++ originals).as(originals.size)
          requested <- typed {
            linked(protocols = Set(4)).use { (client, server) =>
              for
                c <- client.channel(4)
                s <- server.channel(4)
                request <- Resource
                  .make(typed(TxSubmissionServer.run(s, sink)).start)(_.cancel)
                  .use { _ =>
                    for
                      _ <- send(c, State.Init, Role.Client, Message.Init)
                      _ <- receive(c, State.Idle, Role.Server)
                      _ <- put(
                        c,
                        State.Ids(true),
                        TxSubmission2Engine.Message.ReplyIds(
                          Vector(TxSubmission2Engine.Offer(EraTxId(from, id), 10))
                        )
                      )
                      req <- c.recvPrefix(TxSubmission2.maxMessageBytes(State.Idle))(
                        eras.decodePrefix(State.Idle, Role.Server, _)
                      )
                      _ <- put(
                        c,
                        State.Txs,
                        TxSubmission2Engine.Message.ReplyTxs(Vector(EraTx(to, replyTx)))
                      )
                      // the server takes it and asks for more ids
                      _ <- receive(c, State.Idle, Role.Server)
                    yield req
                  }
              yield request
            }
          }
          got <- taken.get
        yield (requested, got))
        .map { (requested, got) =>
          assertEquals(
            requested,
            Right(TxSubmission2Engine.Message.RequestTxs(Vector(EraTxId(from, id)))),
            s"$from -> $to"
          )
          assertEquals(got, Vector(EraTx(to, replyTx)), s"$from -> $to")
        }
    }

  test("client offers and serves bodies tagged with every Shelley-based era within reply limits"):
    import xyz.kd5ujc.scarab.protocol.{Era, TxSubmission2Engine}
    import xyz.kd5ujc.scarab.protocol.TxSubmission2.{EraTx, EraTxId}
    val shelleyBased = Vector(
      Era.Shelley,
      Era.Allegra,
      Era.Mary,
      Era.Alonzo,
      Era.Babbage,
      Era.Conway,
      Era.Dijkstra
    )
    val eras = TxSubmission2.eraCodec(TxSubmission2Fixtures.structural)
    val items = shelleyBased.zipWithIndex.map { (era, i) =>
      val tx = Bytes(Vector(0x83, 0xa1, i + 1, 0x01, 0xa0, 0xf6).map(_.toByte))
      val tid = eras.bodyId(EraTx(era, tx)).fold(e => fail(e.message), identity)
      (tid, EraTx(era, tx))
    }
    val heldAll = items.zipWithIndex.map { case ((tid, etx), i) =>
      TxSubmissionClient.Held(tid.id, etx.original.size, i + 1L, tid.era)
    }
    val byId = items.map((tid, etx) => tid.id -> etx).toMap
    val multiSource = new TxSubmissionClient.Source[IO]:
      def reader = TxSubmission2Fixtures.structural
      def after(ticket: Long, max: Int) = IO.pure(heldAll.filter(_.ticket > ticket).take(max))
      def awaitAfter(ticket: Long) = IO.unit
      def bodies(requests: Vector[(Bytes, Long)]) =
        TxSubmissionClient.immutableBodies[IO](txId => IO.pure(byId.get(txId)))(requests)
    def put(
        channel: MuxChannel[IO],
        state: State,
        message: TxSubmission2Engine.Message[EraTxId, EraTx]
    )(using Net) =
      eras.encode(state, Role.Server, message).fold(e => fail(e.toString), channel.send)
    def take(channel: MuxChannel[IO], state: State)(using Net) =
      channel.recvPrefix(eras.maxMessageBytes(state))(eras.decodePrefix(state, Role.Client, _))
    TestControl
      .executeEmbed(typed {
        linked(protocols = Set(4)).use { (client, server) =>
          for
            c <- client.channel(4)
            s <- server.channel(4)
            out <- Resource
              .make(typed(TxSubmissionClient.run(c, multiSource)).start)(_.cancel)
              .use { _ =>
                for
                  _ <- take(s, State.Init)
                  _ <- put(s, State.Idle, TxSubmission2Engine.Message.RequestIds(true, 0, 7))
                  offered <- take(s, State.Ids(true))
                  ids = offered match
                    case TxSubmission2Engine.Message.ReplyIds(os) => os.map(_.transactionId)
                    case other                                    => fail(s"unexpected $other")
                  _ <- put(s, State.Idle, TxSubmission2Engine.Message.RequestTxs(ids))
                  bodies <- take(s, State.Txs)
                yield (ids, bodies)
              }
          yield out
        }
      })
      .map {
        case Right((ids, TxSubmission2Engine.Message.ReplyTxs(bodies))) =>
          assertEquals(ids, items.map(_._1))
          assertEquals(bodies, items.map(_._2))
        case other => fail(s"unexpected $other")
      }

  test("server takes a body sent twice in one reply once, the last copy, and keeps the peer"):
    import xyz.kd5ujc.scarab.protocol.{Era, TxSubmission2Engine}
    import xyz.kd5ujc.scarab.protocol.TxSubmission2.{EraTx, EraTxId}
    // the V1 inbound keys a reply by id (`Map.fromList`, `Inbound/V1.hs:263`, ouroboros-network
    // c45735a5 and 4646039f): one body an id, the last, and no refusal; ids compare by their hash
    // whatever their era (`OneEraGenTxId`)
    val eras = TxSubmission2.eraCodec(TxSubmission2Fixtures.structural)
    val id = xyz.kd5ujc.scarab.crypto.Blake2b.hash256.hash(Bytes(Vector(0xa0.toByte)))
    def put(
        channel: MuxChannel[IO],
        state: State,
        message: TxSubmission2Engine.Message[EraTxId, EraTx]
    )(using
        Net
    ) = eras.encode(state, Role.Client, message).fold(e => fail(e.toString), channel.send)
    List(
      Vector(EraTx(Era.Conway, transaction), EraTx(Era.Conway, transaction)),
      Vector(EraTx(Era.Conway, transaction), EraTx(Era.Babbage, transaction)),
      Vector(EraTx(Era.Shelley, shelleyTransaction), EraTx(Era.Dijkstra, transaction))
    ).traverse { reply =>
      TestControl
        .executeEmbed(for
          taken <- Ref.of[IO, Vector[Vector[EraTx]]](Vector.empty)
          traced <- Ref.of[IO, Vector[DiffusionEvent]](Vector.empty)
          sink = new TxSubmissionServer.Sink[IO]:
            def reader = TxSubmission2Fixtures.structural
            def known(txId: Bytes) = IO.pure(false)
            def submit(originals: Vector[EraTx])(using
                cats.mtl.Raise[IO, xyz.kd5ujc.scarab.network.NetworkError]
            ) = taken.update(_ :+ originals).as(originals.size)
          next <- typed {
            linked(protocols = Set(4)).use { (client, server) =>
              for
                c <- client.channel(4)
                s <- server.channel(4)
                next <- Resource
                  .make(
                    typed(
                      TxSubmissionServer
                        .run(s, sink, trace = Some(event => traced.update(_ :+ event)))
                    ).start
                  )(_.cancel)
                  .use { _ =>
                    for
                      _ <- send(c, State.Init, Role.Client, Message.Init)
                      _ <- receive(c, State.Idle, Role.Server)
                      _ <- put(
                        c,
                        State.Ids(true),
                        TxSubmission2Engine.Message.ReplyIds(
                          Vector(TxSubmission2Engine.Offer(EraTxId(Era.Conway, id), 10))
                        )
                      )
                      _ <- receive(c, State.Idle, Role.Server)
                      _ <- put(c, State.Txs, TxSubmission2Engine.Message.ReplyTxs(reply))
                      // the server took the reply and asks for more ids, acknowledging the one
                      n <- receive(c, State.Idle, Role.Server)
                    yield n
                  }
              yield next
            }
          }
          got <- taken.get
          events <- traced.get
        yield (next, got, events))
        .map { (next, got, events) =>
          assertEquals(next, Right(Message.RequestIds(true, 1, 3)))
          assertEquals(got, Vector(Vector(reply.last)))
          // the trace counts the reply's two bodies, as the reference lists the reply's ids
          // (`Inbound/V1.hs` 311, 327, ouroboros-network c45735a5): one taken, the other rejected
          assertEquals(
            events,
            Vector(
              DiffusionEvent.TransactionsCollected(2),
              DiffusionEvent.TransactionsProcessed(1, 1)
            )
          )
        }
    }.void

  test(
    "server submits a reply's bodies in the order their ids were advertised, each id's last body"
  ):
    import xyz.kd5ujc.scarab.protocol.{Era, TxSubmission2Engine}
    import xyz.kd5ujc.scarab.protocol.TxSubmission2.{EraTx, EraTxId}
    // a parent advertised before its child is submitted first whatever the order of the reply: the reference
    // submits the acknowledged ids' bodies in the order of the unacknowledged ids (`txsReady`,
    // `Inbound/V1.hs:361-366`, ouroboros-network 7732e7ec), the last body of an id from the reply's map
    val eras = TxSubmission2.eraCodec(TxSubmission2Fixtures.structural)
    val parent = EraTx(Era.Conway, transaction)
    val child =
      EraTx(Era.Conway, Bytes(Vector(0x84, 0xa1, 0x00, 0x00, 0xa0, 0xf5, 0xf6).map(_.toByte)))
    def idOf(tx: EraTx) =
      eras.bodyId(tx).fold(e => fail(e.toString), identity)
    def put(
        channel: MuxChannel[IO],
        state: State,
        message: TxSubmission2Engine.Message[EraTxId, EraTx]
    )(using
        Net
    ) = eras.encode(state, Role.Client, message).fold(e => fail(e.toString), channel.send)
    List(Vector(parent, child, parent), Vector(child, parent), Vector(parent, child)).traverse {
      reply =>
        TestControl
          .executeEmbed(for
            taken <- Ref.of[IO, Vector[Vector[EraTx]]](Vector.empty)
            sink = new TxSubmissionServer.Sink[IO]:
              def reader = TxSubmission2Fixtures.structural
              def known(txId: Bytes) = IO.pure(false)
              def submit(originals: Vector[EraTx])(using
                  cats.mtl.Raise[IO, xyz.kd5ujc.scarab.network.NetworkError]
              ) = taken.update(_ :+ originals).as(originals.size)
            _ <- typed {
              linked(protocols = Set(4)).use { (client, server) =>
                for
                  c <- client.channel(4)
                  s <- server.channel(4)
                  next <- Resource
                    .make(typed(TxSubmissionServer.run(s, sink)).start)(_.cancel)
                    .use { _ =>
                      for
                        _ <- send(c, State.Init, Role.Client, Message.Init)
                        _ <- receive(c, State.Idle, Role.Server)
                        _ <- put(
                          c,
                          State.Ids(true),
                          TxSubmission2Engine.Message.ReplyIds(
                            Vector(
                              TxSubmission2Engine.Offer(idOf(parent), 10),
                              TxSubmission2Engine.Offer(idOf(child), 10)
                            )
                          )
                        )
                        _ <- receive(c, State.Idle, Role.Server)
                        _ <- put(c, State.Txs, TxSubmission2Engine.Message.ReplyTxs(reply))
                        n <- receive(c, State.Idle, Role.Server)
                      yield n
                    }
                yield next
              }
            }
            got <- taken.get
          yield got)
          .map(got => assertEquals(got, Vector(Vector(parent, child)), clue(reply)))
    }.void

  for duplicate <- List(false, true) do
    test(
      s"server rejects ${if duplicate then "duplicate" else "excess"} offers before calling sink"
    ):
      TestControl
        .executeEmbed(for
          called <- Ref.of[IO, Boolean](false)
          sink = new TxSubmissionServer.Sink[IO]:
            def reader = TxSubmission2Fixtures.structural
            def known(txId: Bytes) = called.set(true).as(false)
            def submit(originals: Vector[xyz.kd5ujc.scarab.protocol.TxSubmission2.EraTx])(using
                cats.mtl.Raise[IO, xyz.kd5ujc.scarab.network.NetworkError]
            ) = called.set(true).as(originals.size)
          result <- typed {
            linked(protocols = Set(4)).use { (client, server) =>
              for
                c <- client.channel(4)
                s <- server.channel(4)
                ended <- Resource
                  .make(typed(TxSubmissionServer.run(s, sink)).start)(_.cancel)
                  .use { running =>
                    for
                      _ <- send(c, State.Init, Role.Client, Message.Init)
                      _ <- receive(c, State.Idle, Role.Server)
                      offers = Vector.tabulate(if duplicate then 2 else 4)(n =>
                        RelayOffer(id(if duplicate then 0 else n), 10)
                      )
                      _ <- send(c, State.Ids(true), Role.Client, Message.ReplyIds(offers))
                      end <- running.joinWithNever
                    yield end
                  }
              yield ended
            }
          }
          touched <- called.get
        yield (result, touched))
        .map { (result, touched) =>
          val failure =
            if duplicate then TxSubmissionPolicy.Violation.DuplicateOffer
            else TxSubmissionPolicy.Violation.ExcessOffers(4, 3)
          assertEquals(result, Right(Left(NetworkError.TxSubmission(failure))))
          assert(!touched)
        }

  private val sink: TxSubmissionServer.Sink[IO] = new TxSubmissionServer.Sink[IO]:
    def reader = TxSubmission2Fixtures.structural
    def known(txId: Bytes) = IO.pure(false)
    def submit(originals: Vector[xyz.kd5ujc.scarab.protocol.TxSubmission2.EraTx])(using
        cats.mtl.Raise[IO, xyz.kd5ujc.scarab.network.NetworkError]
    ) = IO.pure(0)

  test("requested bodies use the reference shortWait10s instead of the old60s"):
    TestControl
      .executeEmbed(typed {
        linked(protocols = Set(4)).use { (client, server) =>
          for
            c <- client.channel(4)
            s <- server.channel(4)
            running <- typed(TxSubmissionServer.run(s, sink)).start
            _ <- send(c, State.Init, Role.Client, Message.Init)
            _ <- receive(c, State.Idle, Role.Server)
            _ <- send(
              c,
              State.Ids(true),
              Role.Client,
              Message.ReplyIds(Vector(RelayOffer(id(1), 10)))
            )
            _ <- receive(c, State.Idle, Role.Server)
            ended <- running.joinWithNever
            elapsed <- IO.monotonic
          yield (ended, elapsed)
        }
      })
      .map(result =>
        assertEquals(result, Right((Left(NetworkError.Timeout(4, "Txs")), 10.seconds)))
      )

  test("blocking ID wait remains indefinite and resource cancellation owns the server fiber"):
    TestControl
      .executeEmbed(typed {
        linked(protocols = Set(4)).use { (client, server) =>
          for
            c <- client.channel(4)
            s <- server.channel(4)
            ended <- Deferred[IO, Either[NetworkError, Unit]]
            result <- typed(TxSubmissionServer.run(s, sink))
              .flatMap(ended.complete)
              .background
              .use { _ =>
                send(c, State.Init, Role.Client, Message.Init) *>
                  receive(c, State.Idle, Role.Server) *> IO.sleep(120.seconds) *> ended.tryGet
              }
          yield result
        }
      })
      .map(result => assertEquals(result, Right(None)))

  test("the Cardano server retains configured ID counts"):
    typed {
      linked(protocols = Set(4)).use { (client, server) =>
        for
          c <- client.channel(4)
          s <- server.channel(4)
          request <- Resource
            .make(
              Fibers
                .scoped[IO, NetworkError, Unit](NetworkError.Defect(_)) {
                  TxSubmissionServer.run(s, sink, TxSubmissionServer.Settings(idsPerRequest = 9))
                }
                .start
            )(_.cancel)
            .use { serving =>
              for
                _ <- send(c, State.Init, Role.Client, Message.Init)
                request <- receive(c, State.Idle, Role.Server)
                _ <- send(c, State.Ids(true), Role.Client, Message.Done)
                _ <- serving.joinWithNever.flatMap(Fibers.land[IO, NetworkError, Unit])
              yield request
            }
        yield request
      }
    }.map(result => assertEquals(result, Right(Message.RequestIds(true, 0, 9))))
