// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import xyz.kd5ujc.scarab.node.mempool.RelayedTransactions
import cats.effect.{IO, Ref, Resource}
import cats.mtl.Handle
import cats.syntax.all.*
import com.comcast.ip4s.*
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.{ChainError, PeerError, StorageError}
import xyz.kd5ujc.scarab.network.*
import xyz.kd5ujc.scarab.network.selection.FailureClass
import xyz.kd5ujc.scarab.node.forge.ForgedChain
import xyz.kd5ujc.scarab.node.log.NodeEvent
import xyz.kd5ujc.scarab.protocol.{
  ChainSync,
  EbHash,
  EbPoint,
  LeiosFetchFault,
  LeiosFetchRefusal,
  LeiosWord,
  NtNHeader,
  NtnVersion
}
import xyz.kd5ujc.scarab.storage.LeiosStoreError

/** A decoder that throws on a peer's input is the connection's failure, not the node's: the policy
  * turns on where the exception came from (network `RethrowPolicy.hs`, `ShutdownPeer` for an
  * exception in a mini-protocol thread; consensus `Node/RethrowPolicy.hs`, `ShutdownNode` only for
  * storage). A defect of the node itself, and storage, still stop it.
  */
class PeerDefectPolicySuite extends FailsOnUncaught:
  private val cause = new IllegalStateException("injected decoder defect")

  /** A decoder's own typed refusal, which the defect boundary passes through unchanged. */
  private enum Refused:
    case Malformed

  private val sites = Vector(
    PeerError.InputSite.Wire(Protocols.ChainSync),
    PeerError.InputSite.Wire(Protocols.KeepAlive),
    PeerError.InputSite.Bearer,
    PeerError.InputSite.ChainSyncHeader,
    PeerError.InputSite.FetchedBlock(ChainSync.Point.Origin)
  )

  test("the decoder's defect reaches the node as a failure of the peer with its original cause") {
    Peer.networkFault(NetworkError.DecoderDefect(Protocols.ChainSync, cause)) match
      case Fault.Failed(PeerError.InputDefect(PeerError.InputSite.Wire(protocol), thrown)) =>
        assertEquals(protocol, Protocols.ChainSync)
        assert(thrown eq cause)
      case other => fail(s"unexpected $other")
  }

  test(
    "the bearer reader's defect reaches the node as a failure of the peer with its cause (issue 463)"
  ) {
    Peer.networkFault(NetworkError.BearerDefect(cause)) match
      case Fault.Failed(PeerError.InputDefect(PeerError.InputSite.Bearer, thrown)) =>
        assert(thrown eq cause)
      case other => fail(s"unexpected $other")
  }

  test("the node's own exception answering a peer reaches the peer, never the node (issue 564)") {
    Peer.networkFault(NetworkError.ServingDefect(Protocols.TxSubmission2, cause)) match
      case Fault.Failed(error @ PeerError.ServingDefect(protocol, thrown)) =>
        assertEquals(protocol, Protocols.TxSubmission2)
        assert(thrown eq cause)
        // the connection closes and nothing is counted against the peer
        assertEquals(FailurePolicy.classify(error), FailureClass.NotThePeers)
        assertEquals(FailurePolicy.disposition(SessionEnd.Failed(error)), Disposition.Backoff)
      case other => fail(s"unexpected $other")
  }

  test("a next block our ChainSync server no longer keeps ends the connection, uncharged (#924)") {
    val notKept = NetworkError.NotKept(Protocols.ChainSync, ChainSync.Point.Origin)
    Peer.networkFault(notKept) match
      case Fault.Failed(error @ PeerError.NotKept(seen)) =>
        assertEquals(seen, notKept)
        // the governor counts nothing against the peer and keeps its pending reset
        assertEquals(FailurePolicy.classify(error), FailureClass.NotThePeers)
        assertEquals(FailurePolicy.disposition(SessionEnd.Failed(error)), Disposition.Backoff)
      case other => fail(s"unexpected $other")
  }

  test("a range our BlockFetch server refuses ends the connection, the peer tried again later") {
    // the reference's rethrow policy makes NoGenesisBlock, BlockGCed and both InvalidIteratorRange
    // exceptions `ShutdownPeer` (consensus 82ecba329 Node/RethrowPolicy.hs:72-100): the peer is
    // neither forgotten nor exempt from the error delay
    val point = ChainSync.Point.Block(ChainSync.UInt64.saturating(BigInt(3)), Bytes(Vector(1)))
    Vector(
      NetworkError.RangeRefusal.NoGenesisBlock,
      NetworkError.RangeRefusal.InvalidIteratorRange(point, ChainSync.Point.Origin),
      NetworkError.RangeRefusal.InvalidIteratorRangeError(point, ChainSync.Point.Origin),
      NetworkError.RangeRefusal.BlockGCed(point)
    ).foreach { refusal =>
      val refused = NetworkError.RangeRefused(refusal)
      Peer.networkFault(refused) match
        case Fault.Failed(error @ PeerError.RangeRefused(seen)) =>
          assertEquals(seen, refused)
          assertEquals(FailurePolicy.classify(error), FailureClass.Transient, refusal.toString)
          assertEquals(FailurePolicy.disposition(SessionEnd.Failed(error)), Disposition.Backoff)
        case other => fail(s"unexpected $other")
    }
  }

  test("a LeiosFetch request refused ends the connection, charged only when the peer's (#54)") {
    val point = EbPoint(
      LeiosWord.Word64.from(BigInt(7)).fold(e => fail(e.toString), identity),
      EbHash.fromBytes(Bytes(Vector.fill(32)(4)))
    )
    // the reference's handler throws each, `ShutdownPeer` (ouroboros-consensus 2416493b
    // LeiosDemoLogic.hs:263-307): a request for what this node does not hold is the peer's, tried
    // again after the error delay; our own store's failure is not counted against the peer (owner
    // decision 2026-10-28, issue 567); a request past the bound is Scarab's own refusal, counted as
    // one for a transaction not held (#1968)
    Vector(
      LeiosFetchRefusal.UnknownBlockRequested(point) -> FailureClass.Transient,
      LeiosFetchRefusal.UnknownTxsRequested(point, Vector(0, 3)) -> FailureClass.Transient,
      LeiosFetchRefusal.TxsRequestTooLarge(point, 500000L) -> FailureClass.Transient,
      LeiosFetchRefusal.Store(LeiosStoreError.FormatMissing) -> FailureClass.NotThePeers
    ).foreach { (refusal, expected) =>
      val refused = NetworkError.LeiosFetchRefused(refusal)
      Peer.networkFault(refused) match
        case Fault.Failed(error @ PeerError.LeiosFetchRefused(seen)) =>
          assertEquals(seen, refused)
          assertEquals(FailurePolicy.classify(error), expected, refusal.toString)
          assertEquals(FailurePolicy.disposition(SessionEnd.Failed(error)), Disposition.Backoff)
        case other => fail(s"unexpected $other")
    }
  }

  test("a LeiosNotify reply refused ends the connection, the peer tried again later (#54)") {
    val point = EbPoint(
      LeiosWord.Word64.from(BigInt(7)).fold(e => fail(e.toString), identity),
      EbHash.fromBytes(Bytes(Vector.fill(32)(4)))
    )
    // the reference's handler throws each, which no rethrow policy names: `ShutdownPeer`
    // (ouroboros-consensus 2416493b NodeToNode.hs:615-768)
    Vector(
      xyz.kd5ujc.scarab.ledger.LeiosNotifyFault.AnnouncementMissing,
      xyz.kd5ujc.scarab.ledger.LeiosNotifyFault.UnexpectedCancel,
      xyz.kd5ujc.scarab.ledger.LeiosNotifyFault.Announcement(
        BigInt(7),
        Bytes(Vector.fill(32)(1)),
        xyz.kd5ujc.scarab.ledger.AnnouncementError.TooOld
      ),
      xyz.kd5ujc.scarab.ledger.LeiosNotifyFault.Offer(
        xyz.kd5ujc.scarab.ledger.InvalidOffer.ClosureOfferWithoutAnnouncement(point)
      )
    ).foreach { fault =>
      val error = PeerError.LeiosNotify(fault)
      Peer.networkFault(NetworkError.BearerClosed(NetworkError.Closure.AbortedBy(error))) match
        case Fault.Failed(seen) =>
          assertEquals(seen, error)
          assertEquals(FailurePolicy.classify(error), FailureClass.Transient, fault.toString)
          assertEquals(FailurePolicy.disposition(SessionEnd.Failed(error)), Disposition.Backoff)
        case other => fail(s"unexpected $other")
    }
    // the vote state's defect is the node's own: nothing is counted against the peer
    val undecided = PeerError.LeiosVoteUndecided(
      xyz.kd5ujc.scarab.crypto.bls.BlsFixtures.rbHash(1),
      xyz.kd5ujc.scarab.ledger.LeiosCertificationDefect.CommitteeOfNode11_1
    )
    assertEquals(FailurePolicy.classify(undecided), FailureClass.NotThePeers)
  }

  test("a LeiosFetch answer refused ends the connection, the peer tried again later (#54)") {
    val point = EbPoint(
      LeiosWord.Word64.from(BigInt(7)).fold(e => fail(e.toString), identity),
      EbHash.fromBytes(Bytes(Vector.fill(32)(4)))
    )
    val size = LeiosWord.Word32.wrap(10)
    // the reference's client throws `ExnLeiosFetchInvalidReply`, which the rethrow policy maps to
    // `theyBuggyOrEvil`, `ShutdownPeer` (ouroboros-consensus e77b540d
    // `Node/RethrowPolicy.hs:135, 158`)
    Vector(
      LeiosFetchFault.BodyHashMismatch(point, point.hash),
      LeiosFetchFault.TxsCountMismatch(point, 1, 2),
      LeiosFetchFault.JobCommitmentMismatch(point, 0),
      LeiosFetchFault.BlockWrongSize(point, size, size),
      LeiosFetchFault.ClosureTooBig(point, 11L, size),
      LeiosFetchFault.TxDefinitelyTooBig(
        point,
        xyz.kd5ujc.scarab.protocol.LeiosWord.Word64.fromUnsigned(12L),
        xyz.kd5ujc.scarab.protocol.LeiosWord.Word64.fromUnsigned(11L)
      )
    ).foreach { fault =>
      val refused = NetworkError.LeiosFetchInvalidReply(fault)
      Peer.networkFault(refused) match
        case Fault.Failed(error @ PeerError.LeiosFetchInvalidReply(seen)) =>
          assertEquals(seen, refused)
          assertEquals(FailurePolicy.classify(error), FailureClass.Transient, fault.toString)
          assertEquals(FailurePolicy.disposition(SessionEnd.Failed(error)), Disposition.Backoff)
        case other => fail(s"unexpected $other")
    }
  }

  test("a LeiosNotify request beyond the pipelining depth ends the connection, retried later") {
    // the reference's server throws `ExnLeiosNotifyExcessiveRequests`, which no rethrow policy
    // names: `ShutdownPeer` (ouroboros-consensus 2416493b LeiosDemoOnlyTestNotify.hs:675-678 and
    // 700-703)
    val excessive = NetworkError.LeiosNotifyExcessiveRequests(1000)
    Peer.networkFault(excessive) match
      case Fault.Failed(error @ PeerError.LeiosNotifyExcessiveRequests(seen)) =>
        assertEquals(seen, excessive)
        assertEquals(FailurePolicy.classify(error), FailureClass.Transient)
        assertEquals(FailurePolicy.disposition(SessionEnd.Failed(error)), Disposition.Backoff)
      case other => fail(s"unexpected $other")
  }

  test("two certification claims for one election cost the peer the connection, tried again") {
    val error = PeerError.LeiosTwoCertificationClaims(
      xyz.kd5ujc.scarab.protocol.LeiosWord.Word64.clamped(40),
      xyz.kd5ujc.scarab.codec.Bytes(Vector.fill(28)(2.toByte)),
      xyz.kd5ujc.scarab.protocol.EbHash
        .fromBytes(xyz.kd5ujc.scarab.codec.Bytes(Vector.fill(32)(1))),
      xyz.kd5ujc.scarab.protocol.EbHash.fromBytes(xyz.kd5ujc.scarab.codec.Bytes(Vector.fill(32)(3)))
    )
    assertEquals(FailurePolicy.classify(error), FailureClass.Transient)
    assertEquals(FailurePolicy.disposition(SessionEnd.Failed(error)), Disposition.Backoff)
  }

  // issue 567: of unknown origin on a connection, the connection's: it ends, uncharged
  test("a defect of unknown origin on a connection ends that connection, not the node") {
    Peer.networkFault(NetworkError.Defect(cause)) match
      case Fault.Failed(error @ PeerError.ConnectionDefect(thrown)) =>
        assert(thrown eq cause)
        assertEquals(FailurePolicy.classify(error), FailureClass.NotThePeers)
        assertEquals(FailurePolicy.disposition(SessionEnd.Failed(error)), Disposition.Backoff)
      case other => fail(s"unexpected $other")
  }

  test("an input defect closes the connection and backs off: transient, never forgotten") {
    sites.foreach { site =>
      val error = PeerError.InputDefect(site, cause)
      assertEquals(FailurePolicy.classify(error), FailureClass.Transient)
      assertEquals(FailurePolicy.disposition(SessionEnd.Failed(error)), Disposition.Backoff)
      assertEquals(SessionEnd.peerError(SessionEnd.Failed(error)), Some(error))
    }
  }

  test("control: an exception of the node, a storage failure and an internal error stop the node") {
    FailurePolicy.disposition(SessionEnd.Defect(cause)) match
      case Disposition.StopNode(Fatal.Defect(thrown)) => assert(thrown eq cause)
      case other                                      => fail(s"unexpected $other")
    val storage = StorageError.Io("volatile", new java.io.IOException("disk"))
    assertEquals(
      FailurePolicy.disposition(SessionEnd.Storage(storage)),
      Disposition.StopNode(Fatal.Storage(storage))
    )
    assertEquals(
      FailurePolicy.disposition(SessionEnd.Internal(ChainError.NoIntersection)),
      Disposition.StopNode(Fatal.Internal(ChainError.NoIntersection))
    )
  }

  test("a decoder that throws at a node decode site is an input defect with the site and cause") {
    def attempt(site: PeerError.InputSite): IO[Either[PeerError, Int]] =
      Handle
        .allow[PeerError](Peer.decodingInput[IO, Int](site)(throw cause).map(_.asRight[PeerError]))
        .rescue(e => IO.pure(e.asLeft[Int]))
    sites
      .traverse(site => attempt(site).map(site -> _))
      .map(_.foreach { (site, result) =>
        result match
          case Left(PeerError.InputDefect(seen, thrown)) =>
            assertEquals(seen, site)
            assert(thrown eq cause)
          case other => fail(s"unexpected $other")
      })
  }

  test("a decoder that answers is not touched") {
    Handle
      .allow[PeerError](
        Peer
          .decodingInput[IO, Either[Refused, Int]](PeerError.InputSite.ChainSyncHeader)(
            Left(Refused.Malformed)
          )
          .map(_.asRight[PeerError])
      )
      .rescue(e => IO.pure(e.asLeft))
      .map(result => assertEquals(result, Right(Left(Refused.Malformed))))
  }

  private def reported(failure: HandlerFailure[NetworkError]) =
    for
      events <- Ref.of[IO, Vector[NodeEvent]](Vector.empty)
      fatals <- Ref.of[IO, Vector[Fatal]](Vector.empty)
      _ <- ListenerFailures.report[IO](
        "listener-test",
        failure,
        event => events.update(_ :+ event),
        fatal => fatals.update(_ :+ fatal)
      )
      observed <- events.get
      stopped <- fatals.get
    yield (observed, stopped)

  test("a listener connection that ends with a decoder defect is reported without stopping") {
    val error = NetworkError.DecoderDefect(Protocols.LocalTxSubmission, cause)
    reported(HandlerFailure.Domain(error)).map { (events, fatals) =>
      assertEquals(fatals, Vector.empty[Fatal])
      assertEquals(
        events,
        Vector(
          NodeEvent.Inbound(
            "listener-test",
            InboundEvent.Closed(InboundEnd.Connection(ConnectionEnd.fromNetwork(error)))
          )
        )
      )
    }
  }

  test("a listener connection whose answer met the node's own exception ends without stopping") {
    val error = NetworkError.ServingDefect(Protocols.LocalTxSubmission, cause)
    reported(HandlerFailure.Domain(error)).map { (events, fatals) =>
      assertEquals(fatals, Vector.empty[Fatal])
      assertEquals(
        events,
        Vector(
          NodeEvent.Inbound(
            "listener-test",
            InboundEvent.Closed(InboundEnd.Connection(ConnectionEnd.fromNetwork(error)))
          )
        )
      )
    }
  }

  /** What the connection's owner does with the end of a session, as the governor does: it closes
    * the connection with the peer's failure and reports it.
    */
  private def owner(
      mux: Mux[IO],
      result: Either[NetworkError, Either[Fault, Unit]]
  ): IO[Option[PeerError]] = result match
    case Right(Left(Fault.Failed(error))) =>
      mux
        .abort(NetworkError.BearerClosed(NetworkError.Closure.AbortedBy(error)))
        .as(Some(error))
    case Left(error) => IO.pure(faulted(Peer.networkFault(error)))
    case other       => IO.raiseError(new AssertionError(s"unexpected $other"))

  private def faulted(fault: Fault): Option[PeerError] = fault match
    case Fault.Failed(error) => Some(error)
    case Fault.Defect(_)     => None

  test("an outbound ChainSync decoder that throws ends the session with an input defect") {
    val handlers = ServerHandlers[IO, NtNHeader](
      NtNHeader.codec,
      Resource.pure[IO, ChainSyncServer.Source[IO, NtNHeader]](
        new ChainSyncServer.Source[IO, NtNHeader]:
          def intersect(points: Vector[ChainSync.Point]) = IO.pure(Left(ChainSync.Tip.Origin))
          def poll = IO.pure(None)
          def await = IO.never
      ),
      xyz.kd5ujc.scarab.network.Peers.blocksOf((_, _) =>
        IO.pure(xyz.kd5ujc.scarab.network.Peers.unknown)
      ),
      new TxSubmissionServer.Sink[IO]:
        def reader = RelayedTransactions
        def known(id: Bytes) = IO.pure(false)
        def submit(originals: Vector[xyz.kd5ujc.scarab.protocol.TxSubmission2.EraTx])(using
            cats.mtl.Raise[IO, xyz.kd5ujc.scarab.network.NetworkError]
        ) = IO.pure(0)
    )
    val settings = Peer.Settings(
      SocketAddress(host"127.0.0.1", port"3001"),
      42L,
      byronEpochSlots = ForgedChain.geometry.byron.epochSlots
    )
    Peers
      .typed {
        Peers
          .linked(
            protocols = NodeToNodeServer.Protocol,
            client = Mux.Config(duplex = true),
            server = Mux.Config(role = Mux.Role.Responder, duplex = true)
          )
          .use { (client, server) =>
            NodeToNodeServer.start(server, handlers, initiators = true).use { _ =>
              val poisoned = PoisonedMux(client, Protocols.ChainSync, cause)
              Peers
                .typed {
                  NodeToNode
                    .clients[IO, NtNHeader](
                      poisoned,
                      Mux.Role.Initiator,
                      NtnVersion.LatestReleased.number,
                      NtNHeader.codec
                    )
                    .flatMap(
                      Peer.over(_, settings, ChainSyncHeights.origin)
                    )
                    .use(peer => Fault.fiber(peer.intersect(Vector(ChainSync.Point.Origin)).void))
                }
                .flatMap(result => owner(poisoned, result))
            }
          }
      }
      .map {
        case Right(Some(PeerError.InputDefect(site, thrown))) =>
          assertEquals(site, PeerError.InputSite.Wire(Protocols.ChainSync))
          assert(thrown eq cause)
        case other => fail(s"unexpected $other")
      }
      .timeout(20.seconds)
  }
