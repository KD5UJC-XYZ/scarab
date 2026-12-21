// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.tools

import cats.effect.{Deferred, ExitCode, IO, Ref, Resource}
import cats.syntax.all.*
import cats.effect.testkit.TestControl
import java.nio.file.{Files, Path}
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.network.{
  Bearer,
  FailsOnUncaught,
  HandshakeServer,
  IngressLimits,
  Mux,
  MuxChannel,
  NetworkError,
  Peers,
  Protocols,
  recvPrefix
}
import xyz.kd5ujc.scarab.node.mempool.RelayedTransactions
import xyz.kd5ujc.scarab.protocol.{
  Era,
  Handshake,
  NtnVersion,
  ReferenceBuild,
  TxSubmission2,
  TxSubmission2Engine as Engine,
  TxSubmissionPolicy
}
import xyz.kd5ujc.scarab.protocol.ChainSync.{DecodeResult, Role}
import xyz.kd5ujc.scarab.protocol.TxSubmission2.{EraTx, EraTxId, Message, State}

import Peers.typed
import TxSubmitPeer.{Batch, Outcome, Signed, Unreadable}

/** What [[TxSubmitPeer]] offers: a transaction read from the text envelope `cardano-cli` writes,
  * with its id as the node reads it, the batch that refuses duplicates, the source that hands each
  * transaction out once, in order, and the exit each outcome gives.
  */
class TxSubmitPeerSuite extends FailsOnUncaught:
  private def hex(s: String): Bytes = Bytes.fromHex(s).fold(e => fail(e.toString), identity)
  private val devnet = Path.of("fixtures", "dijkstra-devnet")
  private val leios = RelayedTransactions.of(ReferenceBuild.Leios)
  private val dijkstra = TxSubmitPeer.eras("dijkstra")
  private val file = devnet.resolve("transaction.json")
  private def envelope: String = Files.readString(file)

  /** The id `manifest.json` records for the devnet's transaction. */
  private def recordedId: String =
    """"transaction"\s*:\s*\{[^}]*"id"\s*:\s*"([0-9a-f]{64})"""".r
      .findFirstMatchIn(Files.readString(devnet.resolve("manifest.json")))
      .map(_.group(1))
      .getOrElse(fail("no transaction id in manifest.json"))

  private def tx: Signed =
    TxSubmitPeer.signed(file, envelope, leios, dijkstra).fold(u => fail(u.message), identity)

  test("a cardano-cli text envelope gives its transaction and the id the devnet recorded") {
    assertEquals(tx.id.hex, recordedId)
    assert(tx.original.size > 0)
  }

  test("an envelope of another era, not an envelope, not hex or not a transaction is refused") {
    assertEquals(
      TxSubmitPeer.signed(file, envelope, leios, TxSubmitPeer.eras("conway")),
      Left(Unreadable.OtherEra(file, "Tx DijkstraEra"))
    )
    assert(
      TxSubmitPeer.signed(file, "{}", leios, dijkstra) match
        case Left(Unreadable.NotEnvelope(`file`, _)) => true
        case _                                       => false
    )
    assertEquals(
      TxSubmitPeer.signed(file, """{"type":"Tx DijkstraEra","cborHex":"zz"}""", leios, dijkstra),
      Left(Unreadable.NotHex(file))
    )
    assert(
      TxSubmitPeer.signed(
        file,
        """{"type":"Tx DijkstraEra","cborHex":"00"}""",
        leios,
        dijkstra
      ) match
        case Left(Unreadable.NotTransaction(`file`, _)) => true
        case _                                          => false
    )
  }

  test("a batch is not empty and holds no two transactions with the same body") {
    val again = file.resolveSibling("again.tx")
    assertEquals(Batch.of(Vector.empty).map(_.txs.length), Left(Unreadable.Empty))
    assertEquals(
      Batch.of(Vector(tx, tx.copy(file = again))).map(_.txs.length),
      Left(Unreadable.SameBody(file, again))
    )
    // the same body under other witnesses has the same id
    assertEquals(
      Batch.of(Vector(tx, Signed(again, hex("00"), tx.id))).map(_.txs.length),
      Left(Unreadable.SameBody(file, again))
    )
  }

  test("the source offers the batch in order, each once, and its bodies on request") {
    val other = Signed(file.resolveSibling("other.tx"), hex("01"), hex("ab" * 32))
    val third = Signed(file.resolveSibling("third.tx"), hex("02"), hex("cd" * 32))
    val batch = Batch.of(Vector(tx, other, third)).fold(u => fail(u.message), identity)
    val source = TxSubmitPeer.source(batch, Era.Dijkstra, leios)
    for
      first <- source.after(0L, 2)
      rest <- source.after(2L, 8)
      none <- source.after(3L, 8)
      _ <- source.awaitAfter(2L)
      body <- source.bodies(Vector(other.id -> 2L)).map(_.headOption)
      unknown <- source.bodies(Vector(hex("ef" * 32) -> 99L)).map(_.headOption)
    yield
      assertEquals(first.map(h => (h.id, h.ticket)), Vector((tx.id, 1L), (other.id, 2L)))
      assertEquals(rest.map(h => (h.id, h.ticket)), Vector((third.id, 3L)))
      assertEquals(none, Vector.empty)
      assert(first.forall(_.era == Era.Dijkstra))
      assertEquals(body, Some(TxSubmission2.EraTx(Era.Dijkstra, other.original)))
      assertEquals(unknown, None)
  }

  test("only an offering the peer confirmed by the protocol's end succeeds") {
    assertEquals(Outcome.Sent.exitCode, ExitCode.Success)
    assertEquals(Outcome.Unconfirmed.exitCode, ExitCode.Error)
    assertEquals(Outcome.Ended(Right(())).exitCode, ExitCode.Error)
    assertEquals(Outcome.Ended(Left(NetworkError.IngressLimit(4, 1L))).exitCode, ExitCode.Error)
    assertEquals(Outcome.TimedOut(10L).exitCode, ExitCode.Error)
  }

  /** A node of `build` with experimental protocols on, as the peer the tool dials: it offers
    * node-to-node 14 to `latest` under `suite`, the handshake of its build, tells `agreed` the
    * version agreed, answers KeepAlive, and as the side that asks for transactions asks one id,
    * then ten more with that one outstanding, past the window of ten, then its body, then blocks
    * for more. What the tool sent back, in order.
    */
  private def node(
      raw: Bearer[IO],
      build: ReferenceBuild,
      suite: Handshake.Suite,
      latest: NtnVersion,
      agreed: Deferred[IO, Int]
  ): IO[Either[NetworkError, Vector[Message]]] =
    // the node's codec of every Shelley-based era's transactions, as the hard-fork combinator's
    val codec = TxSubmission2.eraCodec(leios)
    typed {
      def send(channel: MuxChannel[IO], state: State, message: Engine.Message[EraTxId, EraTx]) =
        codec.encode(state, Role.Server, message).fold(e => fail(e.message), channel.send)
      def receive(channel: MuxChannel[IO], state: State) =
        channel.recvPrefix(codec.maxMessageBytes(state))(bytes =>
          codec.decodePrefix(state, Role.Client, bytes) match
            case DecodeResult.Failed(e) => fail(e.message)
            case other                  => other
        )
      Mux
        .handshakeResource(
          raw,
          Set(Protocols.Handshake, Protocols.KeepAlive, Protocols.TxSubmission2),
          Mux.Config(role = Mux.Role.Responder, ingress = IngressLimits.nodeToNode(build))
        )
        .use { mux =>
          for
            handshake <- mux.channel(Protocols.Handshake)
            version <- HandshakeServer.run(
              handshake,
              HandshakeServer.offers(42L, duplex = true, maxVersion = latest),
              suite = suite
            )
            _ <- agreed.complete(version.version)
            _ <- mux.installApplication(
              Set.empty,
              Set(Protocols.KeepAlive, Protocols.TxSubmission2)
            )
            keepAlive <- mux.channel(Protocols.KeepAlive)
            pings <- Ref.of[IO, Int](0)
            c <- mux.channel(Protocols.TxSubmission2)
            sent <- Peers
              .serveKeepAlive(keepAlive, pings)
              .background
              .surround(
                for
                  _ <- receive(c, State.Init)
                  _ <- send(c, State.Idle, Engine.Message.RequestIds(true, 0, 1))
                  offered <- receive(c, State.Ids(true))
                  ids = offered match
                    case Engine.Message.ReplyIds(offers) => offers.map(_.transactionId)
                    case _                               => Vector.empty
                  _ <- send(c, State.Idle, Engine.Message.RequestIds(false, 0, 10))
                  fits <- receive(c, State.Ids(false))
                  _ <- send(c, State.Idle, Engine.Message.RequestTxs(ids))
                  bodies <- receive(c, State.Txs)
                  _ <- send(c, State.Idle, Engine.Message.RequestIds(true, 1, 1))
                  done <- receive(c, State.Ids(true))
                yield Vector(offered, fits, bodies, done).map(TxSubmission2.fromEraEngine)
              )
          yield sent
        }
    }

  /** The tool's offering of `tx` under `build` to [[node]]: how it ended, the version agreed if one
    * was, and what the peer received, awaited only after an offering it confirmed (after any other
    * the tool has ended the connection, which the in-memory peer does not see).
    */
  private def offered(
      build: ReferenceBuild,
      suite: Handshake.Suite,
      latest: NtnVersion
  ): IO[(Outcome, Option[Int], Option[Either[NetworkError, Vector[Message]]])] =
    val batch = Batch.of(Vector(tx)).fold(u => fail(u.message), identity)
    val run =
      (Bearer.inMemory[IO](), Deferred[IO, Int]).flatMapN { case ((ours, raw), agreed) =>
        node(raw, build, suite, latest, agreed).start.flatMap { peer =>
          TxSubmitPeer
            .offer(Resource.pure(ours), 42L, build, Era.Dijkstra, 1.hour, batch)
            .flatMap {
              case Outcome.Sent => peer.joinWithNever.map(sent => (Outcome.Sent, Some(sent)))
              case other        => peer.cancel.as((other, None))
            }
            .flatMap((outcome, sent) => agreed.tryGet.map((outcome, _, sent)))
        }
      }
    TestControl.executeEmbed(run)

  test(
    "under the Leios build an rc-2026w51 peer agrees 17, and a request past the window is " +
      "answered with what fits"
  ) {
    // rc-2026w51 offers 14 to 17 with experimental protocols on (`supportedNodeToNodeVersions`,
    // ouroboros-consensus ee9649b0
    // `ouroboros-consensus-cardano/src/ouroboros-consensus-cardano/Ouroboros/Consensus/Cardano/Node.hs:328-334`);
    // its version data carries the Peras flag from 17 only (ouroboros-network b658ab88,
    // `cardano-diffusion/api/lib/Cardano/Network/NodeToNode/Version.hs:158-161, 228-234`), and
    // from 16 its side that offers transactions answers a request past the window with what fits
    // (`txOutboundVersion`, `cardano-diffusion/lib/Cardano/Network/NodeToNode.hs:419-423`)
    offered(ReferenceBuild.Leios, Handshake.Suite.LeiosNodeToNode, NtnVersion.V17).map {
      (outcome, agreed, peer) =>
        assertEquals(outcome, Outcome.Sent)
        assertEquals(agreed, Some(17))
        peer match
          case Some(Right(Vector(Message.ReplyIds(offers), fits, bodies, done))) =>
            assertEquals(offers.map(_.transactionId), Vector(tx.id))
            // one id outstanding, ten asked: what fits the window, none left to offer
            assertEquals(fits, Message.ReplyIds(Vector.empty))
            assertEquals(bodies, Message.ReplyTxs(Vector(tx.original)))
            assertEquals(done, Message.Done)
          case other => fail(s"not what the tool sends: $other")
    }
  }

  // the rule is the version agreed's, not the build's highest: an rc-2026w51 peer without
  // experimental protocols agrees 15 at most (`latestReleasedNodeVersion`, ouroboros-consensus
  // ee9649b0 `ouroboros-consensus-cardano/src/ouroboros-consensus-cardano/Ouroboros/Consensus/Cardano/Node.hs:357`),
  // where the side that offers transactions has no rule but the shared window; at 16 the version
  // data has four fields, the Peras flag coming at 17 (ouroboros-network b658ab88
  // `cardano-diffusion/api/lib/Cardano/Network/NodeToNode/Version.hs:228-234`), and it answers
  // with what fits (`cardano-diffusion/lib/Cardano/Network/NodeToNode.hs:419-423`)
  test(
    "under the Leios build a peer that agrees 15 is answered as at 15: past the window, a violation"
  ) {
    offered(ReferenceBuild.Leios, Handshake.Suite.LeiosNodeToNode, NtnVersion.V15).map {
      (outcome, agreed, _) =>
        assertEquals(agreed, Some(15))
        assertEquals(
          outcome,
          Outcome.Ended(
            Left(
              NetworkError.TxSubmission(
                TxSubmissionPolicy.Violation.RequestedTooManyTxids(10, 1, 10)
              )
            )
          )
        )
    }
  }

  test(
    "under the Leios build a peer that agrees 16 takes the four-field handshake, and the exchange goes on"
  ) {
    offered(ReferenceBuild.Leios, Handshake.Suite.LeiosNodeToNode, NtnVersion.V16).map {
      (outcome, agreed, peer) =>
        assertEquals(outcome, Outcome.Sent)
        assertEquals(agreed, Some(16))
        peer match
          case Some(Right(Vector(Message.ReplyIds(offers), fits, bodies, done))) =>
            assertEquals(offers.map(_.transactionId), Vector(tx.id))
            assertEquals(fits, Message.ReplyIds(Vector.empty))
            assertEquals(bodies, Message.ReplyTxs(Vector(tx.original)))
            assertEquals(done, Message.Done)
          case other => fail(s"not what the tool sends: $other")
    }
  }

  test("under 11.2 the release table is offered, and a request past the window is a violation") {
    // the release builds' versions 14 to 16, the Peras flag from 16, and an outbound side with no
    // rule but the shared window (`NtnVersionTable.Release`), as the tool had them before
    offered(ReferenceBuild.Release11_2, Handshake.Suite.NodeToNode, NtnVersion.V16).map {
      (outcome, agreed, _) =>
        assertEquals(agreed, Some(16))
        assertEquals(
          outcome,
          Outcome.Ended(
            Left(
              NetworkError.TxSubmission(
                TxSubmissionPolicy.Violation.RequestedTooManyTxids(10, 1, 10)
              )
            )
          )
        )
    }
  }
